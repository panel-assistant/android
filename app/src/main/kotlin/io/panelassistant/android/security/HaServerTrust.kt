package io.panelassistant.android.security

import android.util.Log
import java.io.ByteArrayInputStream
import java.lang.reflect.InvocationTargetException
import java.net.Socket
import java.net.URI
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.ManagerFactoryParameters
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.TrustManagerFactorySpi
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * The certificate of the Home Assistant this panel is bound to, as Panel Assistant delivered it.
 *
 * A Home Assistant that serves its own (self-signed or private-CA) certificate fails Android's
 * platform validation. Rather than ever skipping validation, the panel trusts exactly what Panel
 * Assistant handed it, and only for the bound Home Assistant's host:
 *
 *  * the platform's own answer always comes first and is never weakened;
 *  * the delivered certificates are consulted only when the platform refuses, only for a connection
 *    whose peer host is the host of `ha_url`, and only through normal path validation with the
 *    delivered certificates as the trust anchors (or an exact match of the served leaf, for a
 *    self-signed server whose single certificate is both leaf and anchor);
 *  * hostname verification is untouched: callers still run it against the same certificate.
 *
 * [install] puts it in front as the process's first TrustManagerFactory provider, so the dashboard
 * WebView (Chromium verifies through the app's TrustManagerFactory, `cr_X509Util`) and every
 * HttpsURLConnection and OkHttp client take this one rule without per-client wiring. Who may change
 * the delivered certificates is decided in one place, [io.panelassistant.android.http.HaTrustedCertificatesAdmission].
 */
object HaServerTrust {
    private const val TAG = "ha-paneld/tls"
    internal const val PROVIDER_NAME = "PanelAssistantHaTrust"

    /** The setting that holds the delivered certificates (PEM, certificates only). */
    const val SETTING_KEY = "ha_trusted_certificates"

    /** The bound host and its delivered certificates; empty when nothing was delivered. */
    data class Snapshot(val host: String?, val anchors: List<X509Certificate>) {
        companion object { val EMPTY = Snapshot(null, emptyList()) }
    }

    @Volatile private var snapshotSource: (() -> Snapshot)? = null
    @Volatile private var cached: Snapshot? = null

    /** Where the current snapshot comes from; read lazily, never at install (no database at attach time). */
    fun setSource(source: () -> Snapshot) {
        snapshotSource = source
        invalidate()
    }

    /** Bumped by [invalidate], so a read that raced a change is never cached over it. */
    private val generation = java.util.concurrent.atomic.AtomicLong()

    /** Call when `ha_url` or the delivered certificates change. */
    fun invalidate() {
        generation.incrementAndGet()
        cached = null
    }

    private val override = ThreadLocal<Snapshot?>()

    /** A failed read is not cached: the next refused handshake reads again rather than refusing until restart. */
    internal fun snapshot(): Snapshot {
        override.get()?.let { return it }
        cached?.let { return it }
        val before = generation.get()
        val read = runCatching { snapshotSource?.invoke() }.getOrNull() ?: return Snapshot.EMPTY
        if (generation.get() == before) cached = read
        return read
    }

    /**
     * Run [block] with [snapshot] in force on this thread only: the setup handover probes an address and
     * certificate that arrive in the same POST, before either is stored. HttpURLConnection handshakes on
     * the calling thread, so the override reaches exactly that probe.
     */
    fun <T> withSnapshot(snapshot: Snapshot, block: () -> T): T {
        val previous = override.get()
        override.set(snapshot)
        try { return block() } finally { override.set(previous) }
    }

    /** The host of `ha_url` as a TLS peer reports it: lower case, no trailing dot, an IPv6 literal without brackets. */
    fun hostOf(haUrl: String?): String? = runCatching {
        URI(haUrl!!.trim()).host?.lowercase()?.trimEnd('.')?.removePrefix("[")?.removeSuffix("]")
    }.getOrNull()

    fun httpsHostOf(haUrl: String?): String? =
        haUrl?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }?.let(::hostOf)

    /** PEM text → certificates. Anything that is not a certificate is ignored; an empty result means none. */
    fun parsePem(text: String?): List<X509Certificate> {
        if (text.isNullOrBlank()) return emptyList()
        val factory = CertificateFactory.getInstance("X.509")
        val blocks = Regex("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+?-----END CERTIFICATE-----").findAll(text)
        return blocks.mapNotNull { block ->
            runCatching {
                factory.generateCertificate(ByteArrayInputStream(block.value.toByteArray())) as X509Certificate
            }.getOrNull()
        }.toList()
    }

    /** Certificates → PEM text, one block each, in order: the stored form of the setting. */
    fun toPem(certificates: List<X509Certificate>): String = certificates.joinToString("\n") { certificate ->
        val body = java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(certificate.encoded)
        "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----"
    }

    /**
     * The rule, pure: does [chain] (leaf first) as served by [peerHost] validate to the delivered anchors?
     * Never consulted unless the platform already refused the chain.
     */
    fun accepts(chain: Array<out X509Certificate>, peerHost: String?, snapshot: Snapshot, now: Date = Date()): Boolean {
        if (chain.isEmpty() || snapshot.anchors.isEmpty()) return false
        val bound = snapshot.host ?: return false
        if (peerHost == null || peerHost.lowercase().trimEnd('.') != bound) return false
        val leaf = chain[0]
        // A self-signed server: its one certificate is the anchor itself.
        if (snapshot.anchors.any { it.encoded.contentEquals(leaf.encoded) }) {
            return runCatching { leaf.checkValidity(now); true }.getOrDefault(false)
        }
        return runCatching {
            val factory = CertificateFactory.getInstance("X.509")
            val anchorBytes = snapshot.anchors.map { it.encoded }
            val path = chain.filterNot { c -> anchorBytes.any { it.contentEquals(c.encoded) } }
            val params = PKIXParameters(snapshot.anchors.map { TrustAnchor(it, null) }.toSet()).apply {
                isRevocationEnabled = false
                date = now
            }
            CertPathValidator.getInstance("PKIX").validate(factory.generateCertPath(path), params)
            true
        }.getOrDefault(false)
    }

    /**
     * The WebView's certificate-error fallback: proceed only when the error is that the chain is untrusted and
     * nothing else ([onlyUntrusted]), and the served [leaf] passes [accepts] for the host of the page's [url].
     */
    fun allowsWebViewError(leaf: X509Certificate?, url: String?, onlyUntrusted: Boolean): Boolean =
        leaf != null && onlyUntrusted && accepts(arrayOf(leaf), hostOf(url), snapshot())

    /**
     * Wraps the platform trust manager. Exposes the three-argument `checkServerTrusted(chain, authType,
     * host)` that android.net.http.X509TrustManagerExtensions (used by Chromium and OkHttp) looks up by
     * reflection, so the peer host reaches the rule on those paths too.
     */
    class HaTrustManager(private val platform: X509TrustManager) : X509ExtendedTrustManager() {
        private val platformExtended = platform as? X509ExtendedTrustManager
        private val platformHostAware = runCatching {
            platform.javaClass.getMethod(
                "checkServerTrusted",
                Array<X509Certificate>::class.java, String::class.java, String::class.java,
            )
        }.getOrNull()

        private fun fallback(chain: Array<out X509Certificate>, host: String?, refused: CertificateException) {
            val snap = snapshot()
            if (accepts(chain, host, snap)) {
                Log.i(TAG, "accepted $host on the certificate Panel Assistant delivered (platform: ${refused.javaClass.simpleName})")
                return
            }
            if (snap.anchors.isNotEmpty() && host == snap.host) {
                Log.w(TAG, "refused $host: its certificate is not the one Panel Assistant delivered")
            }
            throw refused
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
            platform.checkClientTrusted(chain, authType)

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) =
            platformExtended?.checkClientTrusted(chain, authType, socket) ?: platform.checkClientTrusted(chain, authType)

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) =
            platformExtended?.checkClientTrusted(chain, authType, engine) ?: platform.checkClientTrusted(chain, authType)

        /** No peer host: the platform's answer stands alone. */
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
            platform.checkServerTrusted(chain, authType)

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) {
            try {
                if (platformExtended != null) platformExtended.checkServerTrusted(chain, authType, socket)
                else platform.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                fallback(chain, (socket as? SSLSocket)?.handshakeSession?.peerHost, e)
            }
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) {
            try {
                if (platformExtended != null) platformExtended.checkServerTrusted(chain, authType, engine)
                else platform.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                fallback(chain, engine?.handshakeSession?.peerHost ?: engine?.peerHost, e)
            }
        }

        /** The X509TrustManagerExtensions entry point (Chromium's X509Util, OkHttp's chain cleaner). */
        @Suppress("UNCHECKED_CAST", "unused")
        fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, host: String?): List<X509Certificate> {
            try {
                return if (platformHostAware != null) {
                    platformHostAware.invoke(platform, chain, authType, host) as List<X509Certificate>
                } else {
                    platform.checkServerTrusted(chain, authType); chain.toList()
                }
            } catch (e: InvocationTargetException) {
                val cause = e.targetException
                if (cause is CertificateException) {
                    fallback(chain, host, cause)
                    return chain.toList()
                }
                throw cause
            } catch (e: CertificateException) {
                fallback(chain, host, e)
                return chain.toList()
            }
        }

        /** X509TrustManagerExtensions asks this; delegate when the platform answers it. */
        @Suppress("unused")
        fun isSameTrustConfiguration(hostname1: String?, hostname2: String?): Boolean =
            runCatching {
                platform.javaClass.getMethod("isSameTrustConfiguration", String::class.java, String::class.java)
                    .invoke(platform, hostname1, hostname2) as Boolean
            }.getOrDefault(true)

        override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
    }

    /** Provider SPI: every TrustManagerFactory the process creates wraps the platform's. */
    class Spi : TrustManagerFactorySpi() {
        private var managers: Array<TrustManager> = emptyArray()

        private fun wrap(platform: TrustManagerFactory) {
            managers = platform.trustManagers.map { tm ->
                if (tm is X509TrustManager && tm !is HaTrustManager) HaTrustManager(tm) else tm
            }.toTypedArray()
        }

        override fun engineInit(ks: KeyStore?) {
            val platform = TrustManagerFactory.getInstance(platformAlgorithm, platformProvider!!)
            platform.init(ks)
            wrap(platform)
        }

        override fun engineInit(spec: ManagerFactoryParameters?) {
            val platform = TrustManagerFactory.getInstance(platformAlgorithm, platformProvider!!)
            platform.init(spec)
            wrap(platform)
        }

        override fun engineGetTrustManagers(): Array<TrustManager> = managers
    }

    @Volatile private var platformProvider: Provider? = null
    @Volatile private var platformAlgorithm: String = "PKIX"

    /**
     * Put the wrapper first. Must run before anything in the process builds an SSLContext or a
     * TrustManagerFactory (Application.attachBaseContext). Idempotent.
     */
    fun install() {
        if (Security.getProvider(PROVIDER_NAME) != null) return
        runCatching {
            val algorithm = TrustManagerFactory.getDefaultAlgorithm()
            platformAlgorithm = algorithm
            platformProvider = TrustManagerFactory.getInstance(algorithm).provider
            val provider = object : Provider(PROVIDER_NAME, 1.0, "Panel Assistant: the bound Home Assistant's delivered certificate") {}
            for (alias in setOf(algorithm, "PKIX", "X509", "X.509", "SunX509")) {
                provider.put("TrustManagerFactory.$alias", Spi::class.java.name)
            }
            Security.insertProviderAt(provider, 1)
            Log.i(TAG, "installed ahead of ${platformProvider?.name} for $algorithm")
        }.onFailure { Log.w(TAG, "not installed: ${it.javaClass.simpleName}: ${it.message}") }
    }
}
