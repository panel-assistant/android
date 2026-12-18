package io.panelassistant.android.util

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.io.InputStream
import javax.net.ssl.HttpsURLConnection

/**
 * Home Assistant links and the OAuth token exchange. "Open in Home Assistant" points at this panel's device page,
 * whose random registry id Panel Assistant states ([io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore]).
 */
object HaLink {
    private const val TAG = "HaLink"
    private const val FORM = "application/x-www-form-urlencoded"
    internal const val MAX_HTTP_RESPONSE_BYTES = 2L * 1024L * 1024L
    internal const val MAX_TOKEN_RESPONSE_BYTES = 64L * 1024L
    internal const val MAX_OAUTH_TOKEN_CHARS = 16 * 1024
    internal const val MAX_OAUTH_EXPIRES_IN_SEC = 365L * 24L * 60L * 60L

    /** This panel's device page on [base], the route the panel reaches Home Assistant by. */
    fun deviceUrl(base: String, deviceId: String): String = "${base.trim().trimEnd('/')}/config/devices/device/$deviceId"

    /** Cache owner for a resolution. It includes the Panel Assistant entry because the HA device can change
     * without the renderer endpoint changing (for example after the integration re-adds the panel). */
    internal fun resolutionTarget(base: String, entryId: String): String {
        val normalizedBase = base.trim().trimEnd('/')
        // Keep this persisted value text-safe for migration/export compatibility and
        // unambiguous without relying on a delimiter which could occur in a URL.
        return "v1:${normalizedBase.length}:$normalizedBase:$entryId"
    }

    /** An access token plus its remaining lifetime in seconds (as HA's /auth/token reports `expires_in`). */
    data class TokenSet(val accessToken: String, val expiresInSec: Long)

    /**
     * Outcome of a refresh-token exchange. The distinction matters on an unattended panel: a
     * [Rejected] means the server terminally refused the unchanged refresh request (invalid/revoked
     * token, wrong required client id, or inactive user), while a [Transient] failure (HA
     * restarting, network blip, timeout, 5xx) says nothing about the token and must never be treated
     * as a revocation — nuking a valid login over a flaky moment leaves a wall panel dead until an
     * admin re-provisions it.
     */
    sealed class Refresh {
        data class Success(val tokens: TokenSet) : Refresh()
        /** Home Assistant holds no such grant (HTTP 400): the same answer whichever address carried it. */
        object Rejected : Refresh()
        /** This request was refused (HTTP 401 or 403), as a local-only user's is through a remote
         *  address; another address of the same Home Assistant can still accept the grant. */
        object Denied : Refresh()
        /** [detail] names the transport failure (certificate, DNS, timeout, HTTP 5xx) so an admission
         *  screen can point at the real fault instead of blaming the credential. It is the raw server
         *  or platform text and stays ON the panel; [evidence] is the same failure classified from the
         *  exception type, and is the only form a pasteable diagnostic surface may carry. */
        data class Transient(
            val detail: String? = null,
            val evidence: HaTransportEvidence = HaTransportEvidence.UNKNOWN,
        ) : Refresh()
    }

    data class OAuthTokens(
        val accessToken: String,
        val refreshToken: String,
        val expiresInSec: Long,
    )

    sealed class AuthorizationCodeExchange {
        data class Success(val tokens: OAuthTokens) : AuthorizationCodeExchange()
        object Rejected : AuthorizationCodeExchange()
        object Transient : AuthorizationCodeExchange()
    }

    /** Exchange a browser-issued authorization code without ever exposing the resulting credentials to
     * the browser. Invalid/expired codes are terminal; transport, server and malformed-success failures
     * remain retryable by starting a fresh browser login. */
    fun exchangeAuthorizationCode(
        base: String,
        code: String,
        clientId: String,
    ): AuthorizationCodeExchange {
        if (code.isBlank() || code.length > 4_096 || clientId.isBlank() || clientId.length > 2_048) {
            return AuthorizationCodeExchange.Rejected
        }
        return try {
            val body = post(
                "${base.trimEnd('/')}/auth/token",
                null,
                "grant_type=authorization_code&code=${enc(code)}&client_id=${enc(clientId)}",
                FORM,
                MAX_TOKEN_RESPONSE_BYTES,
            )
            parseAuthorizationCodeTokens(body)?.let(AuthorizationCodeExchange::Success)
                ?: AuthorizationCodeExchange.Transient
        } catch (e: HttpError) {
            Log.i(TAG, "authorization-code exchange failed: HTTP ${e.code}")
            if (e.code in intArrayOf(400, 401, 403)) AuthorizationCodeExchange.Rejected
            else AuthorizationCodeExchange.Transient
        } catch (e: Exception) {
            Log.i(TAG, "authorization-code exchange failed: ${e.javaClass.simpleName}")
            AuthorizationCodeExchange.Transient
        }
    }

    internal fun parseAuthorizationCodeTokens(body: String): OAuthTokens? = runCatching {
        val json = JSONObject(body)
        val access = json.opt("access_token") as? String ?: return@runCatching null
        val refresh = json.opt("refresh_token") as? String ?: return@runCatching null
        val expiresValue = json.opt("expires_in") as? Number ?: return@runCatching null
        val expiresDouble = expiresValue.toDouble()
        if (!expiresDouble.isFinite() || expiresDouble % 1.0 != 0.0) return@runCatching null
        val expires = expiresValue.toLong()
        val tokenType = when (val value = json.opt("token_type")) {
            null -> ""
            is String -> value
            else -> return@runCatching null
        }
        if (access.isBlank() || access.length > MAX_OAUTH_TOKEN_CHARS ||
            refresh.isBlank() || refresh.length > MAX_OAUTH_TOKEN_CHARS ||
            expires !in 1..MAX_OAUTH_EXPIRES_IN_SEC ||
            (tokenType.isNotBlank() && !tokenType.equals("Bearer", ignoreCase = true))
        ) return@runCatching null
        OAuthTokens(access, refresh, expires)
    }.getOrNull()

    /**
     * Exchange a refresh token for a fresh access token (OAuth `grant_type=refresh_token`, the same call
     * the HA Companion makes). Classifies failures — see [Refresh]. Blocking HTTP — call it off the main
     * thread (the renderer's JS-bridge thread is fine).
     */
    fun refreshAccessToken(base: String, refreshToken: String, clientId: String = ""): Refresh =
        refreshAccessToken(base, refreshToken, clientId, tls = null)

    internal fun refreshAccessToken(
        base: String,
        refreshToken: String,
        clientId: String,
        tls: HaWebSocketClients.TlsTrust?,
    ): Refresh = try {
        // client_id must match the one the refresh token was issued for. Default = HA origin (the
        // frontend's own client_id); override to reuse a token from another client (e.g. the Companion).
        val cid = clientId.ifBlank { "${base.trimEnd('/')}/" }
        val json = JSONObject(
            post(
                "${base.trimEnd('/')}/auth/token", null,
                "grant_type=refresh_token&refresh_token=${enc(refreshToken)}&client_id=${enc(cid)}", FORM,
                MAX_TOKEN_RESPONSE_BYTES,
                tls = tls,
            ),
        )
        val access = json.opt("access_token") as? String
        val expires = if (json.has("expires_in")) json.opt("expires_in") as? Number else 1800L
        val seconds = expires?.toDouble()
        val type = json.opt("token_type")
        if (access.isNullOrBlank() || access.length > MAX_OAUTH_TOKEN_CHARS ||
            seconds == null || !seconds.isFinite() || seconds % 1.0 != 0.0 ||
            seconds.toLong() !in 1..MAX_OAUTH_EXPIRES_IN_SEC ||
            (type != null && (type !is String || !type.equals("Bearer", ignoreCase = true)))
        ) {
            Refresh.Transient(
                "token refresh returned an invalid token response",
                HaTransportEvidence(HaTransportFault.PROTOCOL, "InvalidRefreshResponse"),
            )
        } else Refresh.Success(TokenSet(access, seconds.toLong()))
    } catch (e: HttpError) {
        Log.i(TAG, "refresh failed: HTTP ${e.code}")
        // Home Assistant uses 400 for a refresh token it does not hold (revoked, expired, its user
        // deleted or deactivated, a restored older store) and for a wrong required client id, and 403
        // for a user it will not serve from this address. These unchanged requests cannot recover by
        // retrying; 5xx from a restart or proxy and 404 from a wrong endpoint remain
        // transient/configuration evidence.
        if (e.code == 400) {
            Refresh.Rejected
        } else if (e.code == 401 || e.code == 403) {
            Refresh.Denied
        } else {
            Refresh.Transient(
                "token refresh failed: HTTP ${e.code}",
                HaTransportFault.evidenceOfHttpStatus(e.code),
            )
        }
    } catch (e: Exception) {
        Log.i(TAG, "refresh failed: ${e.message}")
        // Classified HERE, where the exception itself is in scope. A caller downstream sees only
        // `detail`, which is the platform's text — the classification cannot be recovered from it
        // without guessing, and guessing from a message is exactly what this avoids.
        Refresh.Transient(e.message, HaTransportFault.evidenceOf(e))
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun post(
        url: String,
        token: String?,
        body: String,
        ctype: String,
        maxResponseBytes: Long = MAX_HTTP_RESPONSE_BYTES,
        tls: HaWebSocketClients.TlsTrust? = null,
    ) = req(url, "POST", token, body, ctype, maxResponseBytes, tls)

    /** Non-2xx HTTP response — typed so callers can tell a definitive server refusal from a network fault. */
    class HttpError(val code: Int, method: String) : RuntimeException("$method -> $code")

    private fun req(
        url: String,
        method: String,
        token: String?,
        body: String?,
        ctype: String?,
        maxResponseBytes: Long = MAX_HTTP_RESPONSE_BYTES,
        tls: HaWebSocketClients.TlsTrust? = null,
    ): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            if (this is HttpsURLConnection && tls != null) sslSocketFactory = tls.socketFactory
            requestMethod = method; connectTimeout = 5000; readTimeout = 5000
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) { doOutput = true; ctype?.let { setRequestProperty("Content-Type", it) } }
        }
        try {
            body?.let { c.outputStream.use { os -> os.write(it.toByteArray()) } }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.use { readHttpBody(it, maxResponseBytes) }.orEmpty()
            if (code !in 200..299) throw HttpError(code, method)
            return text
        } finally {
            c.disconnect()
        }
    }

    internal fun readHttpBody(input: InputStream, maxBytes: Long = MAX_HTTP_RESPONSE_BYTES): String =
        String(BoundedStreams.readBytes(input, maxBytes), Charsets.UTF_8)
}
