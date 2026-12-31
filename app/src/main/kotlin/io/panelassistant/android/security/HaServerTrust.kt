package io.panelassistant.android.security

import android.net.http.X509TrustManagerExtensions
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.ByteArrayInputStream
import java.net.Socket
import java.net.URI
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.ManagerFactoryParameters
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.TrustManagerFactorySpi
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.HttpUrl

/**
 * The certificate of the Home Assistant this panel is bound to, as Panel Assistant delivered it.
 *
 * A Home Assistant that serves its own (self-signed or private-CA) certificate fails Android's
 * platform validation. Rather than ever skipping validation, the panel trusts exactly what Panel
 * Assistant handed it, and only for the bound Home Assistant's host:
 *
 *  * the platform's own answer always comes first and is never weakened;
 *  * the delivered certificates are consulted only when the platform refuses, only for a connection
 *    whose peer host is the host of `ha_url`, and only through normal path validation with a
 *    delivered CA as an anchor or an exact match of a delivered server certificate;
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

    /** Raw settings taken from one committed revision. */
    internal data class Binding(val url: String, val pem: String)
    private data class ParsedBinding(val binding: Binding, val snapshot: Snapshot)

    @Volatile private var bindingSource: (() -> Binding)? = null
    private val parsedBinding = AtomicReference<ParsedBinding?>()
    private val override = ThreadLocal<Snapshot?>()

    /** Read lazily; the settings store must stay closed while the application attaches. */
    internal fun setSource(source: (() -> Binding)?) {
        bindingSource = source
    }

    internal fun snapshot(): Snapshot {
        override.get()?.let { return it }
        val previous = parsedBinding.get()
        val binding = runCatching { bindingSource?.invoke() }.getOrNull() ?: return Snapshot.EMPTY
        if (previous?.binding == binding) return previous.snapshot
        val snapshot = httpsHostOf(binding.url)?.let { Snapshot(it, parsePem(binding.pem)) } ?: Snapshot.EMPTY
        // Every read matches the cached parse against the current binding. A slow reader cannot
        // replace a newer parse that another handshake published while it was reading the settings.
        parsedBinding.compareAndSet(previous, ParsedBinding(binding, snapshot))
        return snapshot
    }

    internal fun currentOverride(): Snapshot? = override.get()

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

    /** The URL's host in the same form as the TLS peer, with any DNS root dot removed. */
    fun hostOf(haUrl: String?): String? = canonicalTlsHost(parseUri(haUrl)?.host)

    fun httpsHostOf(haUrl: String?): String? =
        canonicalTlsHost(parseUri(haUrl)?.takeIf { it.scheme.equals("https", ignoreCase = true) }?.host)

    private fun parseUri(url: String?): URI? = url?.let { runCatching { URI(it.trim()) }.getOrNull() }

    private fun canonicalTlsHost(host: String?): String? {
        if (host == null) return null
        return try {
            // Use the TLS client's own IP/DNS normalization without resolving names.
            HttpUrl.Builder().scheme("https").host(host).build().host.trimEnd('.').takeIf { it.isNotEmpty() }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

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

    private const val TLS_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
    private const val ANY_EXTENDED_KEY_USAGE = "2.5.29.37.0"

    private fun deliveredTrustManager(anchors: List<X509Certificate>, leaf: X509Certificate): X509TrustManager {
        // Android can match a provider anchor by subject and public key. Only delivered CAs
        // grant that authority. A delivered end-entity certificate must match the presented DER.
        val eligibleAnchors = anchors.filter { certificate ->
            certificate.basicConstraints >= 0 || certificate.encoded.contentEquals(leaf.encoded)
        }
        if (eligibleAnchors.isEmpty()) throw CertificateException("No delivered anchor for the presented certificate")
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            eligibleAnchors.forEachIndexed { index, certificate -> setCertificateEntry("ha-$index", certificate) }
        }
        val factory = platformProvider?.let { TrustManagerFactory.getInstance(platformAlgorithm, it) }
            ?: TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        return factory.apply { init(store) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /** Wraps the platform trust manager and exposes Android's host-aware methods to Chromium and OkHttp. */
    class HaTrustManager(private val platform: X509TrustManager) : X509ExtendedTrustManager() {
        private val platformExtended = platform as? X509ExtendedTrustManager
        private val platformHostAware by lazy { X509TrustManagerExtensions(platform) }

        private fun Snapshot.hasAnchorsFor(host: String?): Boolean =
            anchors.isNotEmpty() && this.host != null && canonicalTlsHost(host) == this.host

        private fun <T> fallback(
            chain: Array<out X509Certificate>,
            host: String?,
            refused: CertificateException,
            verify: (X509TrustManager) -> T,
        ): T {
            val snap = snapshot()
            if (chain.isEmpty() || !snap.hasAnchorsFor(host)) throw refused

            try {
                // Some providers skip end-entity checks when the served leaf is also an anchor.
                val leaf = chain[0]
                leaf.checkValidity()
                val usages = leaf.extendedKeyUsage
                if (usages != null && TLS_SERVER_AUTH !in usages && ANY_EXTENDED_KEY_USAGE !in usages) {
                    throw CertificateException("Delivered certificate is not valid for TLS server authentication")
                }
                val result = verify(deliveredTrustManager(snap.anchors, leaf))
                Log.i(TAG, "accepted $host on the certificate Panel Assistant delivered (platform: ${refused.javaClass.simpleName})")
                return result
            } catch (error: Exception) {
                Log.w(TAG, "refused $host on the delivered certificates: ${error.message}")
                refused.addSuppressed(error)
                throw refused
            }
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
                fallback(chain, (socket as? SSLSocket)?.handshakeSession?.peerHost, e) { trust ->
                    if (trust is X509ExtendedTrustManager) trust.checkServerTrusted(chain, authType, socket)
                    else trust.checkServerTrusted(chain, authType)
                }
            }
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) {
            try {
                if (platformExtended != null) platformExtended.checkServerTrusted(chain, authType, engine)
                else platform.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                fallback(chain, engine?.handshakeSession?.peerHost ?: engine?.peerHost, e) { trust ->
                    if (trust is X509ExtendedTrustManager) trust.checkServerTrusted(chain, authType, engine)
                    else trust.checkServerTrusted(chain, authType)
                }
            }
        }

        @Suppress("unused") // Called by X509TrustManagerExtensions.
        fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, host: String?): List<X509Certificate> =
            verifyHostChain(chain, host) { trust ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    hostAware(trust).checkServerTrusted(chain, authType, host)
                } else {
                    // Plain JVM tests have JSSE but no Android host-aware verifier.
                    trust.checkServerTrusted(chain, authType)
                    chain.toList()
                }
            }

        @RequiresApi(Build.VERSION_CODES.BAKLAVA)
        @Suppress("unused") // Called by Android 16 WebView when the peer supplies OCSP or SCT data.
        fun checkServerTrusted(
            chain: Array<X509Certificate>,
            ocspData: ByteArray?,
            tlsSctData: ByteArray?,
            authType: String,
            host: String,
        ): List<X509Certificate> = verifyHostChain(chain, host) { trust ->
            hostAware(trust).checkServerTrusted(chain, ocspData, tlsSctData, authType, host)
        }

        private fun hostAware(trust: X509TrustManager): X509TrustManagerExtensions =
            if (trust === platform) platformHostAware else X509TrustManagerExtensions(trust)

        private fun verifyHostChain(
            chain: Array<X509Certificate>,
            host: String?,
            verify: (X509TrustManager) -> List<X509Certificate>,
        ): List<X509Certificate> = try {
            verify(platform)
        } catch (refused: CertificateException) {
            fallback(chain, host, refused, verify)
        }

        @Suppress("unused") // Called by X509TrustManagerExtensions.
        fun isSameTrustConfiguration(hostname1: String?, hostname2: String?): Boolean {
            val snap = snapshot()
            return snap.hasAnchorsFor(hostname1) == snap.hasAnchorsFor(hostname2) &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
                    platformHostAware.isSameTrustConfiguration(hostname1, hostname2))
        }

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
