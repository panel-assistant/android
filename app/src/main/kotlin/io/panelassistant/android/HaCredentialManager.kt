package io.panelassistant.android

import io.panelassistant.android.util.HaLink
import io.panelassistant.android.util.HaTransportEvidence
import io.panelassistant.android.util.HaWebSocketClients
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The process's one authority for Home Assistant credentials. The renderer's external-auth replies and
 * every native Home Assistant connection take their access token from [resolve]; none refreshes on its
 * own. [DashboardAuth] decides whether a token must be minted; this object owns what happens when it is.
 *
 * - **One refresh per credential generation.** The generation is [HaAuthOwner]: URL, refresh token,
 *   OAuth client id (and a static token). Concurrent callers needing a new access token join one HTTPS
 *   `/auth/token` request and all receive its outcome. The lock guards registration only, never the
 *   network call.
 * - **One write.** Only the caller that made the request persists the result, and only while the
 *   complete stored generation it started from is still current.
 * - **One terminal refusal.** When the configured origin refuses an ordinary refresh token, every
 *   later caller for that generation gets the same refusal without another
 *   request, so N connections converge on one `reauthorization required` state instead of N retry
 *   loops replaying a refused credential. A new generation (sign-in, changed client id or URL) clears
 *   it, and so does [forgetRefusal], the operator's explicit retry. A managed user's sign-in can be
 *   denied by one ingress and still work through another, so a denial stays on the route; a grant
 *   Home Assistant no longer holds is gone at every address, and is the same terminal refusal.
 *
 * Nothing here opens, closes or notifies a socket: each connection asks when it opens or reconnects,
 * so a refresh made for one consumer never recycles another's healthy connection. A static long-lived
 * token never reaches the refresh path.
 */
internal object HaCredentialManager {

    /** Bound on a joiner's wait: the request itself is bounded far below this by [HaLink]'s timeouts. */
    private const val JOIN_TIMEOUT_SEC = 30L

    private class Outcome(
        val refresh: HaLink.Refresh,
        val committed: Boolean,
        val failedRoute: HaConnectionRoute? = null,
    )

    private val lock = Any()
    private val inFlight = HashMap<HaAuthOwner, CompletableFuture<Outcome>>()
    private var refused: HaAuthOwner? = null

    fun resolve(
        config: Config,
        nowSec: Long = System.currentTimeMillis() / 1000,
        force: Boolean = false,
        tls: HaWebSocketClients.TlsTrust? = null,
        stillCurrent: () -> Boolean = { true },
    ): DashboardAuth.Result {
        if (!stillCurrent()) return NOT_ATTEMPTED
        val snapshot = config.haAuthSnapshot()
        val owner = snapshot.stableOwner()
        // Checked before any address is tried: a refused sign-in stays refused while Home Assistant
        // is down, and nothing is sent anywhere on its behalf.
        if (snapshot.url.isNotBlank() && snapshot.refreshToken.isNotBlank() && isRefused(owner)) {
            return DashboardAuth.Result(null, rejected = true)
        }
        val resolution = HaConnectionRoutes.resolve(config, tls)
        val route = resolution.route ?: run {
            if (!stillCurrent() || config.haAuthSnapshot().stableOwner() != owner) return NOT_ATTEMPTED
            val failure = resolution.failure
            if (failure != null &&
                (failure.binding.owner != owner || !HaConnectionRoutes.isCurrent(config, failure.binding))
            ) return NOT_ATTEMPTED
            return DashboardAuth.Result(
                null,
                transientDetail = "Home Assistant connection unavailable",
                transientEvidence = failure?.evidence ?: HaTransportEvidence.UNKNOWN,
                connectionFailure = failure,
            )
        }
        if (route.owner != owner || !stillCurrent()) return NOT_ATTEMPTED
        val managed = HaConnectionRoutes.isManaged(config, owner)
        var refreshOutcome: Outcome? = null
        val result = DashboardAuth.resolve(
            snapshot.url, snapshot.accessToken, snapshot.refreshToken, snapshot.tokenExpiry, nowSec, force,
        ) { _, _ ->
            refresh(config, snapshot, route, nowSec, managed, tls).also { refreshOutcome = it }.refresh
        }
        // A caller whose own authority lapsed, or whose credential generation was replaced while the
        // request was in flight, is told nothing was judged; the old generation's answer is not its.
        if (!stillCurrent() || !HaConnectionRoutes.isCurrent(config, route)) return NOT_ATTEMPTED
        if (refreshOutcome?.committed == false) return NOT_ATTEMPTED
        // Joined refreshes can have started through a different route. Use the route that sent the
        // failed request and leave diagnostics available even if that route no longer owns recovery.
        val failure = refreshOutcome?.failedRoute?.takeIf { result.transientDetail != null }?.let {
            HaConnectionFailure(it, it.url, result.transientEvidence)
        }
        return result.copy(route = route, connectionFailure = failure)
    }

    /** The operator asked to try again: let the next caller put the refused credential to Home Assistant. */
    fun forgetRefusal() {
        synchronized(lock) { refused = null }
    }

    /** Whether Home Assistant refused the sign-in the panel holds now; a new sign-in or address clears it. */
    fun signInRejected(config: Config): Boolean {
        val snapshot = config.haAuthSnapshot()
        val owner = snapshot.stableOwner()
        return snapshot.url.isNotBlank() && snapshot.refreshToken.isNotBlank() && isRefused(owner)
    }

    private fun isRefused(owner: HaAuthOwner): Boolean = synchronized(lock) { refused == owner }

    private fun refresh(
        config: Config,
        snapshot: HaAuthSnapshot,
        route: HaConnectionRoute,
        nowSec: Long,
        managed: Boolean,
        tls: HaWebSocketClients.TlsTrust?,
    ): Outcome {
        val owner = snapshot.stableOwner()
        val future = CompletableFuture<Outcome>()
        val running = synchronized(lock) {
            if (refused == owner) return Outcome(HaLink.Refresh.Rejected, committed = true)
            inFlight.putIfAbsent(owner, future)
        }
        // Joined outside the lock: the request's owner needs it to finish.
        if (running != null) return join(running)
        var outcome = Outcome(HaLink.Refresh.Transient("Home Assistant token refresh failed"), committed = false)
        try {
            if (!HaConnectionRoutes.isCurrent(config, route)) return outcome
            val clientId = snapshot.clientId.ifBlank { "${snapshot.url.trimEnd('/')}/" }
            val fresh = HaLink.refreshAccessToken(route.url, snapshot.refreshToken, clientId, tls)
            if (!HaConnectionRoutes.isCurrent(config, route)) return Outcome(fresh, committed = false)
            outcome = when (fresh) {
                is HaLink.Refresh.Success -> Outcome(
                    fresh,
                    config.setHaRefreshedTokenIfOwned(
                        snapshot,
                        fresh.tokens.accessToken,
                        nowSec + fresh.tokens.expiresInSec,
                    ),
                )
                HaLink.Refresh.Rejected, HaLink.Refresh.Denied -> {
                    // One ingress can deny a valid local-only grant even at the configured URL, and
                    // the caller's reconnect can select another proved origin. A managed route has
                    // proved its Home Assistant, so a grant unknown there is unknown at every address.
                    val onRoute = if (managed) fresh == HaLink.Refresh.Denied else route.url != owner.url
                    if (onRoute) {
                        HaConnectionRoutes.failed(config, route)
                        Outcome(HaLink.Refresh.Transient("Home Assistant connection refused sign-in"), committed = true)
                    } else {
                        synchronized(lock) { refused = owner }
                        Outcome(HaLink.Refresh.Rejected, committed = true)
                    }
                }
                is HaLink.Refresh.Transient -> {
                    HaConnectionRoutes.failed(config, route)
                    Outcome(fresh, committed = true, failedRoute = route)
                }
            }
        } finally {
            synchronized(lock) { inFlight.remove(owner, future) }
            future.complete(outcome)
        }
        return outcome
    }

    private fun join(future: CompletableFuture<Outcome>): Outcome = try {
        future.get(JOIN_TIMEOUT_SEC, TimeUnit.SECONDS)
    } catch (_: TimeoutException) {
        Outcome(HaLink.Refresh.Transient("Home Assistant token refresh timed out"), committed = false)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        Outcome(HaLink.Refresh.Transient("Home Assistant token refresh was interrupted"), committed = false)
    }

    private val NOT_ATTEMPTED = DashboardAuth.Result(null, notAttempted = true)
}
