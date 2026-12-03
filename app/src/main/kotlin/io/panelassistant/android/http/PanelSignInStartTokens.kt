package io.panelassistant.android.http

/** The query field the on-panel sign-in adds to `GET /api/v1/ha/oauth/panel-start`. */
internal const val HA_OAUTH_START_TOKEN_FIELD = "start_token"

/**
 * One-time tokens that let the panel's own sign-in screen start a Home Assistant sign-in through
 * `GET /api/v1/ha/oauth/panel-start`. The sign-in screen runs in this process and asks for a fresh token for
 * every page load; the route consumes it. A request that only comes from the panel's own address (a media
 * URL the panel fetches, say) has no token, so it cannot start a sign-in. Process-wide, so a restart of the
 * HTTP server during setup keeps the screen's tokens valid.
 */
internal class PanelSignInStartTokens(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val newToken: () -> String = ::secureHaOAuthState,
    private val ttlMillis: Long = 2 * 60 * 1_000L,
) {
    private val issued = LinkedHashMap<String, Long>()

    @Synchronized
    fun issue(): String {
        purgeExpired()
        // Each failed load leaves its token unused; only the newest few can still be loading.
        while (issued.size >= LIMIT) issued.remove(issued.keys.first())
        val token = newToken()
        issued[token] = nowMillis() + ttlMillis
        return token
    }

    /** True once for a token [issue] returned that has not expired. */
    @Synchronized
    fun consume(token: String?): Boolean {
        if (token == null || !validHaOAuthState(token)) return false
        purgeExpired()
        return issued.remove(token) != null
    }

    private fun purgeExpired() {
        val now = nowMillis()
        issued.entries.removeAll { it.value <= now }
    }

    companion object {
        private const val LIMIT = 8

        /** The one store the sign-in screen and the HTTP server share. */
        val shared = PanelSignInStartTokens()
    }
}
