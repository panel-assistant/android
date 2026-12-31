package io.panelassistant.android.http

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaOAuthAttemptAuthority
import io.panelassistant.android.i18n.AppLocale
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64

internal const val HA_OAUTH_CALLBACK_PATH = "/api/v1/ha/oauth/callback"

internal enum class HaOAuthReturnSurface { CONFIGURE, SETUP }

/** The only request-derived values admitted into an OAuth attempt. */
internal data class HaOAuthStartSelection(
    val locale: String,
    val returnSurface: HaOAuthReturnSurface,
    val preserveExplicitEnglish: Boolean,
) {
    init {
        require(AppLocale.canonical(locale, allowPseudo = true) == locale)
        require(returnSurface == HaOAuthReturnSurface.SETUP || !preserveExplicitEnglish)
        require(locale == AppLocale.ENGLISH || !preserveExplicitEnglish)
    }
}

/** Trusted, catalogue-derived visible copy for a callback which has successfully claimed its attempt. */
internal data class HaOAuthCallbackCopy(
    val successHeading: String,
    val failureHeading: String,
    val continueAction: String,
    val backToConfigureAction: String,
    val backToSetupAction: String,
    val cancelled: String,
    val invalidCode: String,
    val rejected: String,
    val transient: String,
    val stale: String,
    val commitFailed: String,
    val busy: String,
    val configured: String,
    val reloadMayBeNeeded: String,
    val ambientWarning: String,
) {
    init {
        require(listOf(
            successHeading, failureHeading, continueAction, backToConfigureAction, backToSetupAction, cancelled,
            invalidCode, rejected, transient, stale, commitFailed, busy, configured,
            reloadMayBeNeeded, ambientWarning,
        ).all { it.isNotBlank() && it.length <= MAX_HA_OAUTH_COPY_CHARS })
    }

    companion object {
        val ENGLISH = HaOAuthCallbackCopy(
            successHeading = "Home Assistant configured",
            failureHeading = "Home Assistant sign-in not completed",
            continueAction = "Continue",
            backToConfigureAction = "Back to Configure",
            backToSetupAction = "Back to Setup",
            cancelled = "Home Assistant ended this sign-in before it was complete. Nothing was changed. Start a new sign-in when you are ready.",
            invalidCode = "Home Assistant did not return a valid sign-in code. Nothing was changed. Start a new sign-in.",
            rejected = "Home Assistant did not accept this sign-in. Start a new sign-in.",
            transient = "The panel could not finish signing in with Home Assistant. Nothing was changed. " +
                "Check that this panel can reach Home Assistant on the network, then start a new sign-in.",
            stale = "This panel's Home Assistant connection changed, or another sign-in was started, while this one was open. " +
                "This sign-in was not used. If the panel is still not connected, start a new sign-in.",
            commitFailed = "The panel could not save this sign-in. Start a new sign-in.",
            busy = "The panel was busy with another change, such as an installation or a restore, so this sign-in was not saved. " +
                "When that has finished, start a new sign-in.",
            configured = "Home Assistant is configured.",
            reloadMayBeNeeded = "If the panel's screen does not update, select Reload on the Dashboard tab.",
            ambientWarning = "The panel could not get a reading from the chosen light sensor. Check Ambient light source in Configure → Display.",
        )
    }
}

private const val MAX_HA_OAUTH_COPY_CHARS = 4 * 1024

/** Process-local presentation and return authority. The closed surface prevents an OAuth callback from
 * becoming an open redirect; [preserveExplicitEnglish] exists only for Setup's explicit `?lang=en`. */
internal data class HaOAuthStartContext(
    val locale: String = AppLocale.ENGLISH,
    val returnSurface: HaOAuthReturnSurface = HaOAuthReturnSurface.CONFIGURE,
    val preserveExplicitEnglish: Boolean = false,
    val copy: HaOAuthCallbackCopy = HaOAuthCallbackCopy.ENGLISH,
    /** Exact languages emitted by [copy], supplied by the catalogue resolver. Per-key fallback means
     * this can be the requested locale, English, or both. */
    val contentLanguages: Set<String> = setOf(AppLocale.ENGLISH),
    val useLegacySuccessReturn: Boolean = false,
) {
    init {
        require(AppLocale.canonical(locale, allowPseudo = true) == locale) { "unsupported OAuth callback locale" }
        require(returnSurface == HaOAuthReturnSurface.SETUP || !preserveExplicitEnglish) {
            "explicit English return preservation is Setup-only"
        }
        require(locale == AppLocale.ENGLISH || !preserveExplicitEnglish) {
            "explicit English return preservation requires English"
        }
        require(contentLanguages.isNotEmpty() && contentLanguages.size <= 2) {
            "OAuth callback must declare one or two content languages"
        }
        require(contentLanguages.all { language ->
            AppLocale.canonical(language, allowPseudo = true) == language &&
                (language == locale || language == AppLocale.ENGLISH)
        }) {
            "OAuth callback content languages must be canonical requested-locale or English values"
        }
        require(
            !useLegacySuccessReturn || (
                locale == AppLocale.ENGLISH && returnSurface == HaOAuthReturnSurface.CONFIGURE &&
                    !preserveExplicitEnglish && copy == HaOAuthCallbackCopy.ENGLISH &&
                    contentLanguages == setOf(AppLocale.ENGLISH)
                ),
        ) {
            "legacy OAuth return authority must be the English Configure default"
        }
    }

    fun returnPath(): String {
        val base = when (returnSurface) {
            HaOAuthReturnSurface.CONFIGURE -> "/configure"
            HaOAuthReturnSurface.SETUP -> "/setup"
        }
        val localized = if (locale != AppLocale.ENGLISH || preserveExplicitEnglish) "$base?lang=$locale" else base
        return if (returnSurface == HaOAuthReturnSurface.CONFIGURE) "$localized#cfg-ha_url" else localized
    }

    companion object {
        val ENGLISH_CONFIGURE = HaOAuthStartContext()
        val LEGACY_ENGLISH_CONFIGURE = HaOAuthStartContext(useLegacySuccessReturn = true)
    }
}

/** A browser login attempt contains authority, not credentials. It is process-local, short-lived and
 * consumed exactly once before an authorization code is sent back to Home Assistant. */
internal data class HaOAuthAttempt(
    val haUrl: String,
    val panelOrigin: String,
    val clientId: String,
    val redirectUri: String,
    val expectedOwner: HaAuthOwner,
    val expectedEpoch: Long,
    val startContext: HaOAuthStartContext,
    val haBindingOwnerAuthorized: Boolean,
)

internal data class HaOAuthStart(val authorizationUrl: String)

/** Why a callback's state was refused, so a rejected sign-in names its cause in the log. */
internal enum class HaOAuthRejection {
    MALFORMED,
    /** A newer start replaced it: only the most recent login stays usable. */
    SUPERSEDED,
    EXPIRED,
    ALREADY_USED,
    /** This process never issued it: the app or its HTTP server restarted after the start. */
    UNKNOWN,
}

internal sealed class HaOAuthClaim {
    data class Claimed(val attempt: HaOAuthAttempt) : HaOAuthClaim()
    data class Invalid(val why: HaOAuthRejection) : HaOAuthClaim()
    object WrongOrigin : HaOAuthClaim()
}

internal class HaOAuthFlow(
    private val nowMillis: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val stateToken: () -> String = ::secureHaOAuthState,
    private val ttlMillis: Long = 10 * 60 * 1_000L,
) {
    private data class Pending(val attempt: HaOAuthAttempt, val expiresAtMillis: Long)

    private val pending = LinkedHashMap<String, Pending>()

    /** The last few states that stopped being usable and why; bounded, and none of them is claimable. */
    private val retired = object : LinkedHashMap<String, HaOAuthRejection>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HaOAuthRejection>) = size > RETIRED_LIMIT
    }

    init {
        require(ttlMillis in 1..MAX_TTL_MS)
    }

    @Synchronized
    fun start(
        haUrl: String,
        panelOrigin: String,
        authority: HaOAuthAttemptAuthority,
        startContext: HaOAuthStartContext = HaOAuthStartContext.LEGACY_ENGLISH_CONFIGURE,
        haBindingOwnerAuthorized: Boolean = false,
        onPanel: Boolean = false,
    ): HaOAuthStart {
        purgeExpired()
        // Only the most recently requested login remains usable. The config-owned epoch also blocks
        // an older callback which was claimed before this map could invalidate its state.
        val superseded = pending.size
        pending.keys.forEach { retired[it] = HaOAuthRejection.SUPERSEDED }
        pending.clear()
        val state = generateUniqueState()
        val clientId = "$panelOrigin/"
        val redirectUri = "$panelOrigin$HA_OAUTH_CALLBACK_PATH"
        val attempt = HaOAuthAttempt(
            haUrl,
            panelOrigin,
            clientId,
            redirectUri,
            authority.owner,
            authority.epoch,
            startContext,
            haBindingOwnerAuthorized,
        )
        val lifetime = if (onPanel) MAX_TTL_MS else ttlMillis
        pending[state] = Pending(attempt, nowMillis() + lifetime)
        android.util.Log.i(TAG, "Home Assistant sign-in started; superseded $superseded pending")
        val authorizationUrl = "$haUrl/auth/authorize?" + listOf(
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "response_type" to "code",
            "state" to state,
        ).joinToString("&") { (name, value) -> "${encode(name)}=${encode(value)}" }
        return HaOAuthStart(authorizationUrl)
    }

    /** Consume before token exchange. A wrong-origin callback also burns the disclosed state instead of
     * leaving a valid bearer-like login capability available for a second request. */
    @Synchronized
    fun claim(state: String, panelOrigin: String): HaOAuthClaim {
        if (!validHaOAuthState(state)) return rejected(HaOAuthRejection.MALFORMED)
        purgeExpired()
        val found = pending.remove(state) ?: return rejected(retired[state] ?: HaOAuthRejection.UNKNOWN)
        retired[state] = HaOAuthRejection.ALREADY_USED
        android.util.Log.i(TAG, "Home Assistant sign-in callback claimed")
        return if (found.attempt.panelOrigin == panelOrigin) HaOAuthClaim.Claimed(found.attempt)
        else HaOAuthClaim.WrongOrigin
    }

    @Synchronized
    internal fun pendingCount(): Int {
        purgeExpired()
        return pending.size
    }

    private fun rejected(why: HaOAuthRejection): HaOAuthClaim {
        android.util.Log.i(TAG, "Home Assistant sign-in callback rejected: ${why.name.lowercase()}")
        return HaOAuthClaim.Invalid(why)
    }

    private fun purgeExpired() {
        val now = nowMillis()
        pending.entries.removeAll { (state, entry) ->
            (entry.expiresAtMillis <= now).also { if (it) retired[state] = HaOAuthRejection.EXPIRED }
        }
    }

    private companion object {
        const val TAG = "HaOAuth"
        const val MAX_TTL_MS = 60 * 60 * 1_000L
        const val RETIRED_LIMIT = 8
    }

    private fun generateUniqueState(): String {
        repeat(4) {
            val candidate = stateToken()
            require(validHaOAuthState(candidate)) { "OAuth state generator returned an invalid token" }
            if (candidate !in pending) return candidate
        }
        error("OAuth state generator repeated a live token")
    }
}

internal fun validHaOAuthState(value: String): Boolean =
    value.length in 43..86 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

internal fun secureHaOAuthState(): String = ByteArray(32)
    .also(SecureRandom()::nextBytes)
    .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

/** Strictly turn the request Host header into this panel's HTTP origin. The OAuth client and callback
 * must share this exact host and port; accepting path/userinfo/query ambiguity would weaken that bind. */
internal fun panelHttpOrigin(hostHeader: String?, panelPort: Int): String? {
    if (panelPort !in 1..65_535) return null
    val raw = hostHeader?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 } ?: return null
    if (raw.any { it <= ' ' || it == '\u007f' } || raw.any { it in "/?#@" }) return null
    val uri = runCatching { URI("http://$raw") }.getOrNull() ?: return null
    if (uri.rawAuthority != raw || uri.userInfo != null || uri.rawPath.isNotEmpty() ||
        uri.rawQuery != null || uri.rawFragment != null
    ) return null
    val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase()
        ?.takeIf(String::isNotBlank) ?: return null
    val port = when {
        uri.port == -1 -> panelPort
        uri.port in 1..65_535 -> uri.port
        else -> return null
    }
    val authorityHost = if (':' in host) "[$host]" else host
    val portSuffix = if (port == 80) "" else ":$port"
    return "http://$authorityHost$portSuffix"
}
