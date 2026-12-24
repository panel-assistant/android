package io.panelassistant.android.http

import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.i18n.Strings as AppStrings

/** The WebView update steps for a panel model, keyed by profile id and declared [WebViewPolicy].
 *  The TPA10 (signature-locked, needs the root swap) and the original Shelly Wall Display (Shelly's
 *  own update ZIP) have their own sections; locked vendor and Google-only profiles route by their
 *  declared [WebViewPolicy.ProviderRegime] so imported community profiles receive the same guidance. */
internal fun webViewUpdateSteps(
    profileId: String,
    policy: WebViewPolicy = WebViewPolicy.EMPTY,
): String = when {
    profileId == "tpa10" -> "https://panel-assistant.io/go/docs?page=hardware/tpa10#webview-update-this-first"
    profileId in setOf("shelly-wall-display", "shelly-wall-display-x1", "shelly-wall-display-x2") ->
        "https://panel-assistant.io/go/docs?page=hardware/shelly-wall-display#webview"
    policy.providerRegime == WebViewPolicy.ProviderRegime.LOCKED_VENDOR ->
        "https://panel-assistant.io/go/update-webview#vendor-locked-panels"
    policy.providerRegime == WebViewPolicy.ProviderRegime.GOOGLE_ONLY ->
        "https://panel-assistant.io/go/update-webview#provider-regimes"
    else -> "https://panel-assistant.io/go/update-webview"
}

/** A render-blocking warning; a missing renderer can offer an explicit Companion install. */
internal fun installWarning(
    f: HealthAudit.Finding,
    canInstallCompanion: Boolean,
    strings: AppStrings,
    webViewPolicy: () -> WebViewPolicy = { WebViewPolicy.EMPTY },
    profileId: () -> String,
): String = when (f.kind) {
    HealthAudit.Kind.WEBVIEW_OLD -> webviewOldNotice(
        f.detail, strings, manageInstall = false, profileId = profileId(), webViewPolicy = webViewPolicy(),
    )
    HealthAudit.Kind.NO_RENDERER -> noRendererNotice(
        f, strings,
        action = if (canInstallCompanion) """<button class="pbtn" onclick="installComp('companion','update',this)">${esc(strings.get("install.warning.no_renderer.install_companion"))}</button> <span class="muted">${esc(strings.get("install.warning.no_renderer.progress"))}</span>""" else "",
    )
    HealthAudit.Kind.UPDATE -> "" // shown in the Managed-components card, not as a top warning
    HealthAudit.Kind.SCHEMA_ROLLED_BACK -> schemaRollbackNotice(f.detail, strings)
}

/** Visible "this needs root" notice for a root-gated card/control group — shown (never hidden) so a
 *  no-root user sees the feature and what root would unlock, next to controls rendered disabled. */
internal fun rootLockBanner(unlocks: String, strings: AppStrings, attrs: String = ""): String =
    titled(NoticeSeverity.UNAVAILABLE, formattedString(strings, "install.lock.root_required", "detail" to unlocks), attrs = attrs).html(strings)

internal fun privilegedLockBanner(unlocks: String, strings: AppStrings): String =
    titled(NoticeSeverity.UNAVAILABLE, formattedString(strings, "install.lock.privileged_required", "detail" to unlocks)).html(strings)
