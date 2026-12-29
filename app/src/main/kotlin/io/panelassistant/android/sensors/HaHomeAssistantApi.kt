package io.panelassistant.android.sensors

import io.panelassistant.android.Config
import io.panelassistant.android.DashboardAuth
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionFailure
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haUrl
import io.panelassistant.android.security.AndroidTls13
import io.panelassistant.android.stableOwner
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.HaTransportEvidence
import io.panelassistant.android.util.closeBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal data class HaApiSession(
    val baseUrl: String,
    val accessToken: String?,
    val rejected: Boolean = false,
    val owner: HaAuthOwner? = null,
    /** Set when the token is absent because minting it failed in TRANSPORT (certificate, DNS, timeout,
     *  5xx) — never when the server rejected the credential or none is configured. */
    val transientDetail: String? = null,
    /** The same failure classified from its exception type. [transientDetail] is raw platform text
     *  and may embed the configured host; this is what a pasteable diagnostic surface carries. */
    val transientEvidence: HaTransportEvidence = HaTransportEvidence.NONE,
    /** Set when no credential attempt was made at all — see [DashboardAuth.Result.notAttempted]. */
    val notAttempted: Boolean = false,
    val route: HaConnectionRoute? = null,
    val connectionFailure: HaConnectionFailure? = null,
)

internal fun interface HaApiSessionProvider {
    fun resolve(force: Boolean): HaApiSession

    /** Whether the binding that supplied a transport result still owns the request. */
    fun isCurrent(route: HaConnectionRoute): Boolean = false
}

/** Takes its credentials from [HaCredentialManager], the one owner every Home Assistant consumer shares. */
internal class DashboardHaApiSessionProvider(
    private val config: Config,
    private val stillCurrent: () -> Boolean = { true },
    private val tls: io.panelassistant.android.util.HaWebSocketClients.TlsTrust? = null,
) : HaApiSessionProvider {
    override fun isCurrent(route: HaConnectionRoute): Boolean =
        stillCurrent() && HaConnectionRoutes.isCurrent(config, route)

    override fun resolve(force: Boolean): HaApiSession {
        val expectedUrl = config.haUrl.trim().trimEnd('/')
        val result = HaCredentialManager.resolve(
            config = config,
            force = force,
            tls = tls,
            stillCurrent = { stillCurrent() && config.haUrl.trim().trimEnd('/') == expectedUrl },
        )
        val current = config.haAuthSnapshot()
        val ownsSession = result.session?.accessToken != null &&
            current.url.trim().trimEnd('/') == expectedUrl && current.accessToken == result.session.accessToken &&
            result.route?.let(::isCurrent) == true
        return HaApiSession(
            result.route?.url ?: expectedUrl,
            result.session?.accessToken.takeIf { ownsSession },
            result.rejected,
            current.takeIf { ownsSession }?.stableOwner(),
            result.transientDetail,
            result.transientEvidence,
            result.notAttempted || (result.session != null && !ownsSession),
            result.route.takeIf { ownsSession },
            result.connectionFailure,
        )
    }
}

internal interface HaAmbientTransport {
    suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject?
    suspend fun config(baseUrl: String, accessToken: String): JSONObject
}

internal class HaAuthenticationException(message: String) : RuntimeException(message)

internal open class HaProtocolException(message: String) : RuntimeException(message)

/** Home Assistant, or a proxy in front of it, answered a REST read with the error status [code]. */
internal class HaHttpStatusException(val code: Int) :
    HaProtocolException("Home Assistant REST request failed (HTTP $code)")

/**
 * One bounded, authenticated Home Assistant REST GET. Redirects are refused so the bearer token
 * never follows one; 401/403 are [HaAuthenticationException], any other non-2xx is
 * [HaHttpStatusException], and a 404 is null only when [missingIsNull] says absence is an answer.
 */
internal suspend fun haRestGet(
    baseUrl: String,
    accessToken: String,
    path: String,
    maxBytes: Long,
    connectTimeoutMs: Int,
    readTimeoutMs: Int,
    missingIsNull: Boolean = false,
    openConnection: (URL) -> HttpURLConnection,
): String? = withContext(Dispatchers.IO) {
    val connection = openConnection(URL(baseUrl.trim().trimEnd('/') + path)).apply {
        instanceFollowRedirects = false
        requestMethod = "GET"
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        setRequestProperty("Authorization", "Bearer $accessToken")
        setRequestProperty("Accept", "application/json")
    }
    try {
        val code = connection.responseCode
        if (code !in 200..299) connection.closeBody()
        when {
            code == HttpURLConnection.HTTP_NOT_FOUND && missingIsNull -> null
            code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN ->
                throw HaAuthenticationException("Home Assistant rejected the REST access token")
            code !in 200..299 -> throw HaHttpStatusException(code)
            else -> connection.inputStream.use { input ->
                String(BoundedStreams.readBytes(input, maxBytes), Charsets.UTF_8)
            }
        }
    } finally {
        connection.disconnect()
    }
}

internal class KtorHaAmbientTransport(
    private val openConnection: (URL) -> HttpURLConnection = { AndroidTls13.openRacingConnection(it) },
) : HaAmbientTransport {
    override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? =
        restGet(baseUrl, accessToken, "/api/states/$entityId", MAX_STATE_BYTES, missingIsNull = true)
            ?.let(::JSONObject)

    override suspend fun config(baseUrl: String, accessToken: String): JSONObject =
        JSONObject(checkNotNull(restGet(baseUrl, accessToken, "/api/config", MAX_CONFIG_BYTES)))

    private suspend fun restGet(
        baseUrl: String,
        accessToken: String,
        path: String,
        maxBytes: Long,
        missingIsNull: Boolean = false,
        readTimeoutMs: Int = HTTP_READ_TIMEOUT_MS,
    ): String? = haRestGet(baseUrl, accessToken, path, maxBytes, HTTP_CONNECT_TIMEOUT_MS, readTimeoutMs, missingIsNull, openConnection)

    private companion object {
        const val HTTP_CONNECT_TIMEOUT_MS = 8_000
        const val HTTP_READ_TIMEOUT_MS = 8_000
        const val MAX_STATE_BYTES = 256L * 1024L
        const val MAX_CONFIG_BYTES = 256L * 1024L
    }
}
