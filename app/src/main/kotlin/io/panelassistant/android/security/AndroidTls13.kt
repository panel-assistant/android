package io.panelassistant.android.security

import android.os.Build
import android.os.SystemClock
import android.util.Log
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.Provider
import java.security.Security
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * TLS 1.3 support for Android 8–9 (API < 29) panels.
 *
 * Android 8.1's platform `AndroidOpenSSL` provider stops at TLS 1.2, and its framework
 * `HttpsURLConnection` (`com.android.okhttp`) also strips TLS 1.3 from `ConnectionSpec.MODERN_TLS`
 * and rejects `TLSv1.3` in `TlsVersion.forJavaName`. Installing Conscrypt ahead of platform TLS
 * (without taking over `TrustManagerFactory`, so [HaServerTrust] keeps wrapping Android's CA store
 * and Network Security Config) gives OkHttp and Ktor TLS 1.3, and routing `https` `URL.openConnection`
 * through the app's OkHttp stack brings the remaining `HttpsURLConnection` callers (token refresh,
 * blob transfers, setup handover, REST reads, downloads) onto the same TLS 1.3 path.
 *
 * On Android 10+ (API 29+) the platform already speaks TLS 1.3, so [install] is a no-op.
 */
object AndroidTls13 {
    private const val TAG = "ha-paneld/tls"
    internal const val PROVIDER_NAME = "Conscrypt"
    internal const val FIRST_NATIVE_TLS13_API = Build.VERSION_CODES.Q

    @Volatile private var httpsHandlerInstalled = false

    // Built lazily on the first HTTPS URL.openConnection() call so attachBaseContext pays zero
    // OkHttp setup cost on cold start. No idle pool keeps HaServerTrust.withSnapshot and rotated
    // delivered certificates from ever reusing an earlier handshake's socket; fastFallback(false)
    // keeps synchronous handshakes on the calling thread so ThreadLocal trust overrides apply.
    private val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .fastFallback(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal val httpsStreamHandler: URLStreamHandler = object : URLStreamHandler() {
        override fun getDefaultPort(): Int = 443

        override fun openConnection(u: URL): URLConnection = openHttpsConnection(u)

        override fun openConnection(u: URL, p: Proxy): URLConnection = openHttpsConnection(u, p)
    }

    /**
     * Install Conscrypt and the TLS-1.3-capable `https` URL handler on Android API < 29.
     * Must run in `Application.attachBaseContext` before anything constructs an `SSLContext` or
     * `OkHttpClient`. Idempotent and no-op on API >= 29 (and host JVM where `SDK_INT == 0`).
     */
    fun install(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        install(
            sdkInt = sdkInt,
            installProvider = ::installProvider,
            installHttpsHandler = ::installHttpsUrlHandler,
        )

    internal fun install(
        sdkInt: Int,
        installProvider: () -> Boolean,
        installHttpsHandler: () -> Boolean,
        rollbackProvider: () -> Unit = { Security.removeProvider(PROVIDER_NAME) },
    ): Boolean {
        if (sdkInt !in 1 until FIRST_NATIVE_TLS13_API) return false
        val alreadyPresent = Security.getProvider(PROVIDER_NAME) != null
        if (!installProvider()) return false
        if (!installHttpsHandler()) {
            // Leaving Conscrypt installed without the OkHttp HTTPS handler causes Android 8.1's
            // com.android.okhttp to fail with IllegalArgumentException on negotiated TLSv1.3.
            if (!alreadyPresent) rollbackProvider()
            return false
        }
        return true
    }

    internal fun installProvider(
        isAvailable: () -> Boolean = Conscrypt::isAvailable,
        buildProvider: () -> Provider = {
            Conscrypt.newProviderBuilder()
                .setName(PROVIDER_NAME)
                .provideTrustManager(false)
                .build()
        },
        nowMs: () -> Long = SystemClock::elapsedRealtime,
    ): Boolean {
        if (Security.getProvider(PROVIDER_NAME) != null) return true
        return runCatching {
            val started = nowMs()
            if (!isAvailable()) {
                Log.w(TAG, "bundled Conscrypt unavailable; TLS 1.3 not installed")
                return@runCatching false
            }
            val provider = buildProvider()
            // Keep PanelAssistantHaTrust at position 1 if it is already installed; otherwise
            // install at position 1 so HaServerTrust.install() lands ahead of Conscrypt while
            // still wrapping platform TrustManagerFactory (provideTrustManager = false).
            val position = if (Security.getProvider(HaServerTrust.PROVIDER_NAME) != null) 2 else 1
            Security.insertProviderAt(provider, position)
            val elapsedMs = (nowMs() - started).coerceAtLeast(0L)
            Log.i(TAG, "installed $PROVIDER_NAME TLS 1.3 provider at position $position in ${elapsedMs}ms")
            true
        }.getOrElse { error ->
            Log.w(TAG, "failed to install $PROVIDER_NAME TLS 1.3 provider: ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    private fun installHttpsUrlHandler(): Boolean {
        if (httpsHandlerInstalled) return true
        return runCatching {
            URL.setURLStreamHandlerFactory { protocol ->
                if (protocol.equals("https", ignoreCase = true)) httpsStreamHandler else null
            }
            httpsHandlerInstalled = true
            Log.i(TAG, "routed https URL.openConnection through OkHttp for TLS 1.3")
            true
        }.getOrElse { error ->
            Log.w(TAG, "could not install https URLStreamHandlerFactory: ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    internal fun openHttpsConnection(
        url: URL,
        proxy: Proxy? = null,
        client: OkHttpClient = sharedClient,
    ): HttpsURLConnection = OkHttpHttpsURLConnection(url, client, proxy)

    /**
     * A connection for `http` or `https` that races the host's addresses. `URL.openConnection` tries them one at a
     * time, so where IPv6 is dead every request waits out its connect timeout before it reaches IPv4.
     */
    internal fun openRacingConnection(url: URL, dns: Dns = Dns.SYSTEM): HttpURLConnection =
        OkHttpHttpsURLConnection(url, sharedClient.newBuilder().fastFallback(true).dns(dns).build())
}
