package io.panelassistant.android.panelassistant

import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.commitPanelLocalAccount
import io.panelassistant.android.sensors.KtorHaCurrentUserTransport
import io.panelassistant.android.util.AddressFamilyPolicy
import io.panelassistant.android.util.HaLink
import io.panelassistant.android.util.HaWebSocketClients
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Prove a replacement sign-in on the serving origin while the old sign-in still owns the panel. */
internal class PanelLocalAccountCutover(
    private val config: Config,
    private val tls: HaWebSocketClients.TlsTrust? = null,
    private val onCommitted: () -> Unit,
) {
    private val tokenClient = tls?.let {
        defaultTokenClient.newBuilder().sslSocketFactory(it.socketFactory, it.trustManager).build()
    } ?: defaultTokenClient
    private val userTransport = KtorHaCurrentUserTransport(includeLanguage = false, tls = tls) {
        AddressFamilyPolicy.fromConfig(config.addressFamily)
    }

    suspend fun accept(
        route: HaConnectionRoute,
        instanceId: String,
        userId: String,
        refreshToken: String,
        clientId: String,
        isSessionCurrent: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!userId.matches(USER_ID) || refreshToken.isBlank() || refreshToken.length > HaLink.MAX_OAUTH_TOKEN_CHARS ||
            refreshToken == route.owner.refreshToken || clientId.isBlank() || clientId.length > MAX_CLIENT_ID_CHARS
        ) return@withContext false
        val expected = HaConnectionRoutes.localAccountCutoverRoute(config, route, instanceId, userId)
            ?: return@withContext false
        val origin = HaConnectionRoutes.httpsOrigin(expected.url) ?: return@withContext false
        val request = currentCoroutineContext().job
        val admit = { request.isActive && isSessionCurrent() }
        if (!admit() || !HaConnectionRoutes.verify(config, expected, tls) || !admit()) return@withContext false

        val tokens = exchange(origin, refreshToken, clientId) ?: return@withContext false
        val expiry = nowEpochSec() + tokens.expiresInSec
        if (!admit() || !HaConnectionRoutes.isCurrent(config, expected)) return@withContext false
        val user = try {
            withTimeoutOrNull(CURRENT_USER_TIMEOUT_MS) { userTransport.read(origin, tokens.accessToken).user }
        } catch (_: CancellationException) {
            // A peer can close its WebSocket without cancelling the handoff itself.
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) {
            null
        } ?: return@withContext false
        if (user.opt("id") != userId || user.opt("is_admin") != false || user.opt("is_owner") != false ||
            expiry <= nowEpochSec()
        ) return@withContext false

        val candidate = HaAuthSnapshot(origin, tokens.accessToken, refreshToken, expiry, clientId)
        if (!config.commitPanelLocalAccount(expected, candidate, instanceId, userId, admit)) return@withContext false
        try {
            onCommitted()
        } catch (_: Exception) {
            Log.w(TAG, "Panel account committed, but reconfiguration failed")
        }
        true
    }

    /** This exchange has its own absolute deadline and rejects redirect or malformed responses. */
    private fun exchange(origin: String, refreshToken: String, clientId: String): HaLink.TokenSet? = try {
        val form = FormBody.Builder().add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken).add("client_id", clientId).build()
        val request = Request.Builder().url("$origin/auth/token").post(form).build()
        tokenClient.newCall(request).execute().use { response ->
            if (response.code != 200) return null
            val json = response.body.byteStream().use { JSONObject(HaLink.readHttpBody(it, HaLink.MAX_TOKEN_RESPONSE_BYTES)) }
            val access = json.opt("access_token") as? String ?: return null
            val expires = json.opt("expires_in") as? Number ?: return null
            val seconds = expires.toDouble()
            val type = json.opt("token_type") as? String
            if (access.isBlank() || access.length > HaLink.MAX_OAUTH_TOKEN_CHARS ||
                !seconds.isFinite() || seconds % 1.0 != 0.0 || expires.toLong() !in 1..HaLink.MAX_OAUTH_EXPIRES_IN_SEC ||
                !"Bearer".equals(type, ignoreCase = true)
            ) return null
            HaLink.TokenSet(access, expires.toLong())
        }
    } catch (_: Exception) {
        null
    }

    private fun nowEpochSec(): Long = System.currentTimeMillis() / 1_000L

    private companion object {
        const val TAG = "ha-paneld/local-account"
        val USER_ID = Regex("[0-9a-f]{32}")
        const val MAX_CLIENT_ID_CHARS = 2_048
        const val CURRENT_USER_TIMEOUT_MS = 10_000L

        val defaultTokenClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .retryOnConnectionFailure(false)
                .callTimeout(7, TimeUnit.SECONDS)
                .build()
        }
    }
}
