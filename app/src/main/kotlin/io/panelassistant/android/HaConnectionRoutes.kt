package io.panelassistant.android

import android.content.SharedPreferences
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.HaTransportEvidence
import io.panelassistant.android.util.HaTransportFault
import io.panelassistant.android.util.HaWebSocketClients
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

/** Account identity is configured; a route is only a way to reach that same authenticated instance. */
internal data class HaConnectionRoute(val owner: HaAuthOwner, val url: String, val epoch: Long)

/** A failed request's actual destination and the route binding under which it was tried. */
internal data class HaConnectionFailure(
    val binding: HaConnectionRoute,
    val url: String,
    val evidence: HaTransportEvidence,
) {
    fun isBoundCertificateRefusal(): Boolean =
        evidence.fault == HaTransportFault.TLS_TRUST && HaConnectionRoutes.isBoundHttpsOrigin(binding.owner, url)
}

internal data class HaConnectionResolution(
    val route: HaConnectionRoute? = null,
    val failure: HaConnectionFailure? = null,
)

internal data class HaConnectionAdvertisement(val instanceId: String, val userId: String, val urls: List<String>) {
    companion object {
        fun parse(value: JSONObject?): HaConnectionAdvertisement? {
            value ?: return null
            val instance = value.opt("instance_id") as? String ?: return null
            val user = value.opt("user_id") as? String ?: return null
            val urls = value.optJSONArray("urls") ?: return null
            if (!instance.matches(Regex("[0-9a-f]{32}")) || !user.matches(Regex("[0-9a-f]{32}")) ||
                urls.length() > 4) return null
            val normalized = (0 until urls.length()).map { index ->
                HaConnectionRoutes.normalize(urls.opt(index) as? String ?: return null) ?: return null
            }.distinct()
            return HaConnectionAdvertisement(instance, user, normalized)
        }
    }
}

/**
 * Uses the caller's existing IO/retry lane. The public UUID distinguishes an honest reassigned LAN
 * endpoint, not an active attacker. TLS uses normal platform trust and hostname validation.
 */
internal object HaConnectionRoutes {
    const val RECORD_KEY = "device_local_ha_connection_routes"
    const val EPOCH_KEY = "device_local_ha_route_epoch"
    const val MANAGED_REFRESH_KEY = "device_local_ha_managed_refresh_hash"
    private const val TAG = "ha-paneld/routes"
    private const val CHECK_INTERVAL_MS = 60_000L
    private const val RETURN_HOLD_MS = 5 * 60_000L
    private val selectionLock = Any()
    private val proofClient = okhttp3.OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
        .connectTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    private var preferredOwner: HaConnectionRoute? = null
    private var nextCheckMs = 0L
    private var successes = 0
    private var failureOwner: HaAuthOwner? = null
    private val failures = LinkedHashMap<String, Long>()
    private val loggedRefusals = LinkedHashMap<String, String>()
    @Volatile internal var logRefusal: (String) -> Unit = { android.util.Log.i(TAG, it) }

    internal fun normalize(raw: String): String? = runCatching {
        if (raw.length > 2048 || raw != raw.trim()) return null
        val uri = URI(raw)
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in listOf("", "/") ||
            uri.port !in -1..65535 || uri.port == 0) return null
        URI(scheme, null, uri.host.lowercase(), uri.port.takeUnless {
            it == (if (scheme == "https") 443 else 80)
        } ?: -1, null, null, null).toASCIIString()
    }.getOrNull()

    internal fun httpsOrigin(raw: String): String? = normalize(raw)?.takeIf { it.startsWith("https://") }

    internal fun isBoundHttpsOrigin(owner: HaAuthOwner, url: String): Boolean =
        httpsOrigin(owner.url)?.let { it == httpsOrigin(url) } == true

    internal fun refreshFingerprint(refreshToken: String): String = digest(refreshToken)

    internal fun isManaged(config: Config, owner: HaAuthOwner): Boolean {
        val managed = config.managedHaRefreshFingerprint()
        return managed.isNotEmpty() && owner.refreshToken.isNotEmpty() && managed == refreshFingerprint(owner.refreshToken)
    }

    private fun fingerprint(owner: HaAuthOwner): String {
        val value = listOf(owner.url, owner.refreshToken, owner.clientId, owner.staticAccessToken)
            .joinToString("") { "${it.length}:$it" }
        return digest(value)
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Non-secret key of the account a learned record belongs to; facts stored beside it carry the same key. */
    fun ownerKey(config: Config): String = fingerprint(config.haAuthSnapshot().stableOwner())

    /** [ownerKey] for a credential owner already in hand, such as the native transport's demand. */
    fun ownerKey(owner: HaAuthOwner): String = fingerprint(owner)

    private fun record(config: Config, owner: HaAuthOwner): JSONObject? = runCatching {
        JSONObject(config.haConnectionRecord()).takeIf {
            it.optString("owner") == fingerprint(owner) &&
                HaConnectionAdvertisement.parse(it.optJSONObject("connection")) != null
        }
    }.getOrNull()

    // An instance ID alone cannot authenticate a plaintext endpoint. A panel using a delivered
    // certificate keeps TLS even when the integration advertises Core's original HTTP origin.
    private fun allowsRoute(config: Config, owner: HaAuthOwner, url: String): Boolean =
        !url.startsWith("http://") || !owner.url.startsWith("https://", ignoreCase = true) ||
            config.stringPref(HaServerTrust.SETTING_KEY).isBlank()

    fun current(config: Config): HaConnectionRoute = config.synchronizedTransaction {
        val owner = config.haAuthSnapshot().stableOwner()
        val record = record(config, owner)
        val advertisement = HaConnectionAdvertisement.parse(record?.optJSONObject("connection"))
        val selected = record?.optString("selected")
        val url = selected?.takeIf {
            it == owner.url || (it in advertisement?.urls.orEmpty() && allowsRoute(config, owner, it))
        } ?: owner.url
        val effective = if (isManaged(config, owner)) {
            if (record == null) "" else (httpsOrigin(url) ?: httpsOrigin(owner.url)).orEmpty()
        } else url
        HaConnectionRoute(owner, effective, config.haRouteEpoch())
    }

    fun isCurrent(config: Config, route: HaConnectionRoute): Boolean = current(config) == route

    fun hasLearned(config: Config): Boolean = record(config, config.haAuthSnapshot().stableOwner()) != null

    fun matchesLearnedInstance(config: Config, uuid: String): Boolean =
        record(config, config.haAuthSnapshot().stableOwner())?.optJSONObject("connection")?.optString("instance_id") == uuid

    fun managedAccountConnection(config: Config, owner: HaAuthOwner): HaConnectionAdvertisement? =
        if (isManaged(config, owner)) {
            HaConnectionAdvertisement.parse(record(config, owner)?.optJSONObject("connection"))
        } else null

    fun verify(config: Config, route: HaConnectionRoute, tls: HaWebSocketClients.TlsTrust? = null): Boolean {
        val url = route.url
        if (url.isEmpty() || !isCurrent(config, route)) return false
        val known = HaConnectionAdvertisement.parse(record(config, route.owner)?.optJSONObject("connection"))
            ?: return !isManaged(config, route.owner)
        return proveRoute(url, known.instanceId, proofClient(tls)).matched && isCurrent(config, route)
    }

    /**
     * The Panel Assistant config entry the last accepted hello named for this account, or null when the
     * integration did not send one. It names this panel's Home Assistant device directly.
     */
    fun panelAssistantEntryId(config: Config): String? =
        record(config, config.haAuthSnapshot().stableOwner())?.optString("entry_id")?.takeIf(String::isNotEmpty)

    /** Only a successful, still-owned authenticated hello may teach routes, and the entry it names. */
    fun learn(
        config: Config,
        route: HaConnectionRoute,
        advertisement: HaConnectionAdvertisement,
        entryId: String? = null,
        update: (SharedPreferences.Editor.() -> Unit)? = null,
    ): Boolean =
        config.synchronizedTransaction {
            if (!isCurrent(config, route)) return@synchronizedTransaction false
            val previous = record(config, route.owner)
            val known = HaConnectionAdvertisement.parse(previous?.optJSONObject("connection"))
            val managed = isManaged(config, route.owner)
            if (managed && (known == null || httpsOrigin(route.url) == null)) return@synchronizedTransaction false
            if (known != null && (known.instanceId != advertisement.instanceId || known.userId != advertisement.userId)) {
                return@synchronizedTransaction false
            }
            val admitted = if (managed) {
                // An omitted address can still reach this Core. Resolve re-proves each origin before use.
                val configured = httpsOrigin(route.owner.url)
                val peers = (advertisement.urls + known?.urls.orEmpty()).mapNotNull(::httpsOrigin)
                    .filterNot { it == configured }
                advertisement.copy(urls = peers)
            } else advertisement
            val value = recordValue(route.owner, route.url, admitted, entryId)
            // First binding retires any pre-learning renderer whose origin policy still allowed an
            // HTTP-to-HTTPS upgrade. Thereafter only the proved effective origin inherits credentials.
            val next = value.toString()
            if (next == previous?.toString()) update == null || config.durableCommit(update)
            else config.commitHaConnectionRecord(route, next, changedRoute = known == null, update = update)
        }

    private fun recordValue(
        owner: HaAuthOwner,
        selected: String,
        advertisement: HaConnectionAdvertisement,
        entryId: String?,
    ): JSONObject {
        val alternate = listOf(selected).filter { it != owner.url }
        val urls = (alternate + advertisement.urls).distinct().take(4)
        return JSONObject().put("owner", fingerprint(owner))
            .put("selected", selected)
            .put("connection", JSONObject().put("instance_id", advertisement.instanceId)
                .put("user_id", advertisement.userId).put("urls", JSONArray(urls)))
            .apply { entryId?.let { put("entry_id", it) } }
    }

    /** The authenticated hello may have learned this route after the socket took its snapshot. */
    fun localAccountCutoverRoute(
        config: Config,
        sessionRoute: HaConnectionRoute,
        instanceId: String,
        candidateUserId: String,
    ): HaConnectionRoute? = config.synchronizedTransaction {
        val current = current(config)
        val stored = record(config, current.owner)
        val known = HaConnectionAdvertisement.parse(stored?.optJSONObject("connection"))
        val origin = httpsOrigin(current.url) ?: return@synchronizedTransaction null
        current.takeIf {
            known?.instanceId == instanceId && known.userId != candidateUserId &&
                it.owner == sessionRoute.owner && origin == normalize(sessionRoute.url)
        }
    }

    /** Carry the verified installation's candidate addresses into the new account. Resolve proves each before use. */
    fun localAccountConnectionRecord(
        config: Config,
        previousOwner: HaAuthOwner,
        owner: HaAuthOwner,
        serving: String,
        instanceId: String,
        userId: String,
    ): String? {
        val learned = HaConnectionAdvertisement.parse(record(config, previousOwner)?.optJSONObject("connection"))
            ?.takeIf { it.instanceId == instanceId } ?: return null
        val connection = learned.copy(userId = userId, urls = learned.urls.mapNotNull(::httpsOrigin))
        return recordValue(owner, serving, connection, null).toString()
    }

    /** A bound endpoint proves its own instance before either an access or refresh token leaves. */
    fun resolve(config: Config, tls: HaWebSocketClients.TlsTrust? = null): HaConnectionResolution {
        val route = current(config)
        val managed = isManaged(config, route.owner)
        val stored = record(config, route.owner) ?: return HaConnectionResolution(route.takeUnless { managed })
        val known = HaConnectionAdvertisement.parse(stored.optJSONObject("connection")) ?: return HaConnectionResolution()
        val now = System.nanoTime() / 1_000_000L
        val candidates = synchronized(selectionLock) {
            if (failureOwner != route.owner) { failureOwner = route.owner; failures.clear() }
            failures.entries.removeAll { it.value <= now }
            // A failed route yields to its peers but is never the reason nothing is tried.
            val urls = listOf(route.url, route.owner.url) + known.urls
            (if (managed) urls.mapNotNull(::httpsOrigin) else urls).distinct()
                .filter { allowsRoute(config, route.owner, it) }.sortedBy { failures[it] ?: Long.MIN_VALUE }
        }
        // Network work never holds either the configuration lock or the route bookkeeping lock.
        val client = proofClient(tls)
        var failure: HaConnectionFailure? = null
        for (url in candidates) {
            val proof = proveRoute(url, known.instanceId, client)
            if (!proof.matched) {
                val tried = HaConnectionFailure(route, url, proof.evidence)
                // Retrying peers can reorder the plan. If none connects, the bound origin's own
                // certificate refusal is still decisive, regardless of which address ran first.
                if (failure == null || tried.isBoundCertificateRefusal() ||
                    (failure.evidence == HaTransportEvidence.UNKNOWN && tried.evidence != HaTransportEvidence.UNKNOWN)
                ) failure = tried
                continue
            }
            if (!isCurrent(config, route)) return HaConnectionResolution()
            if (url == route.url) return HaConnectionResolution(route)
            android.util.Log.i(TAG, "Home Assistant route moves from ${route.url} to $url")
            stored.put("selected", url)
            if (!config.commitHaConnectionRecord(route, stored.toString(), changedRoute = true)) {
                return HaConnectionResolution()
            }
            val selected = HaConnectionRoute(route.owner, url, route.epoch + 1)
            return HaConnectionResolution(selected.takeIf { isCurrent(config, it) })
        }
        return HaConnectionResolution(failure = failure?.takeIf { isCurrent(config, route) })
    }

    /** A proved identity alone does not make an endpoint usable. Actual transport failures try peers. */
    fun failed(config: Config, route: HaConnectionRoute) {
        if (!isCurrent(config, route)) return
        synchronized(selectionLock) {
            if (failureOwner != route.owner) { failureOwner = route.owner; failures.clear() }
            failures[route.url] = System.nanoTime() / 1_000_000L + CHECK_INTERVAL_MS
            while (failures.size > 5) failures.remove(failures.keys.first())
        }
    }

    /** Called at the native owner's existing ping cadence. Three spaced successes follow a quiet hold. */
    fun preferredCandidate(config: Config, nowMs: Long = System.nanoTime() / 1_000_000L): HaConnectionRoute? {
        val route = current(config)
        val preferred = if (isManaged(config, route.owner)) {
            httpsOrigin(route.owner.url) ?: return null
        } else route.owner.url
        if (route.url == preferred) return null
        val stored = record(config, route.owner) ?: return null
        val known = HaConnectionAdvertisement.parse(stored.optJSONObject("connection")) ?: return null
        synchronized(selectionLock) {
            if (preferredOwner != route) {
                preferredOwner = route
                successes = 0
                nextCheckMs = nowMs + RETURN_HOLD_MS
            }
            if (nowMs < nextCheckMs) return null
            nextCheckMs = nowMs + CHECK_INTERVAL_MS
        }
        val proved = proveRoute(preferred, known.instanceId).matched
        return synchronized(selectionLock) {
            if (preferredOwner != route || !isCurrent(config, route)) return@synchronized null
            successes = if (proved) successes + 1 else 0
            if (successes >= 3) route else null
        }
    }

    /** The existing connector must also authenticate a temporary socket before a healthy route is retired. */
    fun preferredResult(config: Config, expected: HaConnectionRoute, authenticated: Boolean,
                        nowMs: Long = System.nanoTime() / 1_000_000L): Boolean = synchronized(selectionLock) {
        successes = 0
        nextCheckMs = nowMs + RETURN_HOLD_MS
        if (!authenticated || !isCurrent(config, expected) ||
            (isManaged(config, expected.owner) && httpsOrigin(expected.owner.url) == null)
        ) return@synchronized false
        val stored = record(config, expected.owner) ?: return@synchronized false
        stored.put("selected", expected.owner.url)
        config.commitHaConnectionRecord(expected, stored.toString(), changedRoute = true)
    }

    private fun proofClient(tls: HaWebSocketClients.TlsTrust?): okhttp3.OkHttpClient = tls?.let {
        proofClient.newBuilder().sslSocketFactory(it.socketFactory, it.trustManager).build()
    } ?: proofClient

    internal data class Proof(
        val matched: Boolean,
        val evidence: HaTransportEvidence = HaTransportEvidence.UNKNOWN,
        val retryable: Boolean = false,
    )

    /**
     * Whether [base] answers as [instance]. A kept-alive connection the network dropped without a word (every
     * existing socket stalling while a new one is answered, ha-integration #25) times out and proves nothing
     * about the route, so a proof that fails in transport is asked once more on a new socket before the route
     * yields to a peer. The retry gets a pool of its own: evicting idle connections clears them only at that
     * instant, and a concurrent proof can return another stale socket to the shared pool before the retry
     * takes one.
     */
    internal fun proveRoute(base: String, instance: String, client: okhttp3.OkHttpClient = proofClient): Proof {
        val normalized = normalize(base) ?: return Proof(matched = false)
        val proof = prove(client, normalized, instance)
        if (!proof.retryable) return proof
        client.connectionPool.evictAll()
        // The retry also waits out one lost SYN: Linux resends it after 1 s and 3 s, and a Wi-Fi panel's
        // capture showed answers 1.3 to 2.8 s after the first SYN, past the 2 s window of a first attempt.
        val fresh = client.newBuilder()
            .connectionPool(okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.MILLISECONDS))
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        return prove(fresh, normalized, instance)
    }

    private fun refused(
        base: String,
        reason: String,
        evidence: HaTransportEvidence = HaTransportEvidence.UNKNOWN,
        retryable: Boolean = false,
        dedupKey: String = reason,
    ): Proof {
        val shouldLog = synchronized(selectionLock) {
            if (loggedRefusals[base] == dedupKey) false else {
                loggedRefusals[base] = dedupKey
                while (loggedRefusals.size > 16) loggedRefusals.remove(loggedRefusals.keys.first())
                true
            }
        }
        if (shouldLog) logRefusal("Home Assistant route $base did not prove itself: $reason")
        return Proof(matched = false, evidence = evidence, retryable = retryable)
    }

    private fun prove(client: okhttp3.OkHttpClient, base: String, instance: String): Proof = try {
        // No cookies, Authorization, supplied UUID, redirects or cached replies. This endpoint returns
        // the server's own UUID; a 401 or another instance is not credential authority.
        val request = okhttp3.Request.Builder().url("$base/api/panel_assistant/instance")
            .header("Cache-Control", "no-cache").build()
        client.newCall(request).execute().use { response ->
            if (response.code != 200) {
                refused(base, "HTTP ${response.code}", HaTransportFault.evidenceOfHttpStatus(response.code))
            } else {
                val matched = response.body.byteStream().use {
                    JSONObject(String(BoundedStreams.readBytes(it, 4096), Charsets.UTF_8)).opt("instance_id") == instance
                }
                if (matched) {
                    synchronized(selectionLock) { loggedRefusals.remove(base) }
                    Proof(matched = true)
                } else refused(base, "another instance")
            }
        }
    } catch (failure: java.net.UnknownHostException) {
        refused(base, failure.javaClass.simpleName, HaTransportFault.evidenceOf(failure))
    } catch (failure: java.net.ConnectException) {
        refused(base, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", HaTransportFault.evidenceOf(failure))
    } catch (failure: java.net.SocketTimeoutException) {
        refused(
            base,
            "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}",
            HaTransportFault.evidenceOf(failure),
            retryable = true,
            dedupKey = failure.javaClass.simpleName,
        )
    } catch (failure: java.io.IOException) {
        refused(base, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", HaTransportFault.evidenceOf(failure), retryable = true)
    } catch (failure: Exception) {
        refused(base, failure.javaClass.simpleName, HaTransportFault.evidenceOf(failure))
    }
}
