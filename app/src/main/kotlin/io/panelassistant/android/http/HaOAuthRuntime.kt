package io.panelassistant.android.http

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.beginHaOAuthAttempt
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.isHaOAuthAttemptCurrent
import io.panelassistant.android.stableOwner
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.sensors.HaCurrentUserClient
import io.panelassistant.android.util.HaLink
import io.panelassistant.android.util.LocalAdminEndpoint
import io.panelassistant.android.util.localIpv4
import io.panelassistant.android.util.localIpv6
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class HaOAuthRuntime(
    private val config: Config,
    private val catalogueLoader: () -> CatalogueLoader,
    private val haOAuthExchange: (String, String, String) -> HaLink.AuthorizationCodeExchange,
    private val autoBrightnessHttpApi: AutoBrightnessHttpApi,
    private val applyAccepted: suspend (
        accepted: Map<String, String>, expectedHaAuthOwner: HaAuthOwner, expectedHaOAuthEpoch: Long,
        haBindingOwnerAuthorized: Boolean,
    ) -> ApplyAcceptedResult,
    private val setupNeedsUser: () -> Boolean,
) {
    private val haOAuthFlow = HaOAuthFlow()
    private val haOAuthStartLock = Any()
    private val haCurrentUser = HaCurrentUserClient(config)

    fun pendingCount(): Int = haOAuthFlow.pendingCount()

    fun routes(): HaOAuthRouteDependencies =
        HaOAuthRouteDependencies(
            panelPort = config.httpPort,
            start = { haUrl, panelOrigin, ownerAuthorized ->
                startHaOAuth(haUrl, panelOrigin, haBindingOwnerAuthorized = ownerAuthorized)
            },
            startOnPanel = { haUrl, panelOrigin, ownerAuthorized ->
                startHaOAuth(haUrl, panelOrigin, haBindingOwnerAuthorized = ownerAuthorized, onPanel = true)
            },
            relayedPanelOrigin = {
                LocalAdminEndpoint.externalUrl(localIpv4(), localIpv6(), config.httpPort)?.removeSuffix("/")
            },
            startWithContext = { haUrl, panelOrigin, context, ownerAuthorized ->
                startHaOAuth(haUrl, panelOrigin, context, ownerAuthorized)
            },
            startContext = { selection ->
                val strings = catalogueLoader().strings(selection.locale)
                HaOAuthStartContext(
                    locale = selection.locale,
                    returnSurface = selection.returnSurface,
                    preserveExplicitEnglish = selection.preserveExplicitEnglish,
                    copy = haOAuthCallbackCopy(strings),
                    contentLanguages = strings.languages(setOf("oauth.callback.")).toSet(),
                )
            },
            allowPseudoLocale = BuildConfig.DEBUG,
            consumeStartToken = PanelSignInStartTokens.shared::consume,
            claim = haOAuthFlow::claim,
            exchange = { attempt, code -> withContext(Dispatchers.IO) {
                haOAuthExchange(attempt.haUrl, code, attempt.clientId)
            } },
            complete = ::completeHaOAuth,
            status = haCurrentUser::status,
            // Same journey rule as the QR: an unfinished panel returns to guided setup so
            // the wizard can show the render-proof/completion step, a finished one to
            // Configure. Evaluated at callback time, after the token has committed.
            successReturnPath = {
                if (!setupNeedsUser()) "/configure#cfg-ha_url" else "/setup"
            },
        )

    private fun startHaOAuth(
        haUrl: String,
        panelOrigin: String,
        context: HaOAuthStartContext = HaOAuthStartContext.ENGLISH_CONFIGURE,
        haBindingOwnerAuthorized: Boolean,
        onPanel: Boolean = false,
    ): HaOAuthStart? = synchronized(haOAuthStartLock) {
        val authority = config.synchronizedTransaction {
            if (haBindingOwnerAuthorized || !config.restApiAuthorization().off) config.beginHaOAuthAttempt()
            else null
        } ?: return@synchronized null
        haOAuthFlow.start(haUrl, panelOrigin, authority, context, haBindingOwnerAuthorized, onPanel)
    }

    private fun haOAuthCallbackCopy(strings: AppStrings): HaOAuthCallbackCopy = HaOAuthCallbackCopy(
        successHeading = strings.get("oauth.callback.success_heading"),
        failureHeading = strings.get("oauth.callback.failure_heading"),
        continueAction = strings.get("oauth.callback.action.continue"),
        backToConfigureAction = strings.get("oauth.callback.action.back_to_configure"),
        backToSetupAction = strings.get("oauth.callback.action.back_to_setup"),
        cancelled = strings.get("oauth.callback.cancelled"),
        invalidCode = strings.get("oauth.callback.invalid_code"),
        rejected = strings.get("oauth.callback.rejected"),
        transient = strings.get("oauth.callback.transient"),
        stale = strings.get("oauth.callback.stale"),
        commitFailed = strings.get("oauth.callback.commit_failed"),
        busy = strings.get("oauth.callback.busy"),
        configured = strings.get("oauth.callback.configured"),
        reloadMayBeNeeded = strings.get("oauth.callback.reload_may_be_needed"),
        ambientWarning = strings.get("oauth.callback.ambient_warning"),
    )

    private suspend fun completeHaOAuth(
        attempt: HaOAuthAttempt,
        tokens: HaLink.OAuthTokens,
    ): HaOAuthCompletion {
        val expiry = System.currentTimeMillis() / 1_000L + tokens.expiresInSec
        val accepted = linkedMapOf(
            "ha_url" to attempt.haUrl,
            "ha_token" to tokens.accessToken,
            "ha_refresh_token" to tokens.refreshToken,
            "ha_token_expiry" to expiry.toString(),
            "ha_client_id" to attempt.clientId,
        )
        val newOwner = HaAuthSnapshot(
            attempt.haUrl,
            tokens.accessToken,
            tokens.refreshToken,
            expiry,
            attempt.clientId,
        ).stableOwner()
        val result = runCatching {
            applyAccepted(
                accepted,
                attempt.expectedOwner,
                attempt.expectedEpoch,
                attempt.haBindingOwnerAuthorized,
            )
        }
        if (result.isFailure) {
            return if (config.haAuthSnapshot().stableOwner() == newOwner &&
                config.isHaOAuthAttemptCurrent(attempt.expectedEpoch)
            ) {
                HaOAuthCompletion.Success(reloadMayBeNeeded = true)
            } else {
                HaOAuthCompletion.CommitFailed
            }
        }
        when (result.getOrThrow()) {
            ApplyAcceptedResult.Stale,
            is ApplyAcceptedResult.HaCertificateRefused -> return HaOAuthCompletion.Stale
            ApplyAcceptedResult.CommitFailed -> return HaOAuthCompletion.CommitFailed
            // A sign-in sends only the ha_* keys, so the one refusal left is another change holding the panel.
            is ApplyAcceptedResult.CompatibilityRefused -> return HaOAuthCompletion.Busy
            is ApplyAcceptedResult.Applied -> Unit
        }
        val ambientWarning = runCatching {
            config.autoBrightnessHaEntity.takeIf(String::isNotBlank)?.let { entityId ->
                val validation = autoBrightnessHttpApi.validateHaSource(entityId)
                validation.action.statusCode !in 200..299
            } ?: false
        }.getOrDefault(true)
        return HaOAuthCompletion.Success(ambientWarning = ambientWarning)
    }
}
