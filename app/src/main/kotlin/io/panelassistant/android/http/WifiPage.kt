package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.panelassistant.android.control.WifiSetupController
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.util.isLoopbackPeer

/**
 * Loopback-only on-panel Wi-Fi scan and join page (`GET /wifi`).
 *
 * Intentionally mounted outside `ops {}` / `ManageTable` and strictly gated on [isLoopbackPeer]
 * with `Cache-Control: no-store` so Wi-Fi credentials and nearby network lists stay local to the
 * panel itself even when REST API is enabled. Scope is scan and join only (no static IP).
 */
internal fun Route.wifiPageRoute(
    wifi: WifiSetupController,
    directPeer: (ApplicationCall) -> String,
    requestStrings: (ApplicationCall) -> AppStrings,
    pages: () -> PageShell,
    buildToken: () -> String,
) {
    get("/wifi") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        if (!isLoopbackPeer(directPeer(call))) {
            return@get call.respondText(
                """{"error":"loopback_only"}""",
                ContentType.Application.Json,
                HttpStatusCode.Forbidden,
            )
        }
        val strings = requestStrings(call)
        call.response.headers.append(HttpHeaders.Vary, HttpHeaders.AcceptLanguage)
        call.response.headers.append(
            HttpHeaders.ContentLanguage,
            strings.languages(setOf("shell.", "configure.wifi.")).joinToString(", "),
        )
        call.respondText(
            pages().pageShell(
                active = null,
                sectionTitle = strings.get("configure.wifi.title"),
                bodyAttrs = """data-build="${buildToken()}"""",
                rightControls = "",
                body = wifiBody(strings, wifi.capabilities().supported),
                strings = strings,
                translationPrefixes = setOf("shell.", "configure.wifi."),
            ),
            ContentType.Text.Html,
        )
    }
}

internal fun wifiBody(strings: AppStrings, initialSupported: Boolean = true): String {
    val formHidden = if (initialSupported) "" else " hidden"
    return """
<style>
.wifi-wrap{max-width:560px;margin:0 auto}
.wifi-wrap [hidden]{display:none!important}
.wifi-top{margin:0 0 12px}
.wifi-row{display:flex;flex-direction:column;gap:6px;margin-bottom:14px}
.wifi-row label{font-size:.86rem;font-weight:500;color:var(--text)}
.wifi-inline{display:flex;gap:8px;align-items:center}
.wifi-inline select,.wifi-inline input[type=text],.wifi-inline input[type=password]{flex:1;min-width:0}
.wifi-wrap select,.wifi-wrap input[type=text],.wifi-wrap input[type=password]{padding:10px 12px;border-radius:8px;border:1px solid var(--border-strong);background:var(--input-bg);color:var(--text);font-size:.95rem;min-height:44px;box-sizing:border-box}
.wifi-wrap .pbtn{min-height:44px;display:inline-flex;align-items:center;justify-content:center}
.wifi-check{display:flex;align-items:center;gap:8px;font-size:.9rem;margin-bottom:14px;cursor:pointer}
.wifi-actions{display:flex;gap:10px;align-items:center;margin-top:6px}
.wifi-status{font-size:.9rem;margin:0 0 12px}
#wifi-notice{margin-bottom:12px}
</style>
<div class="wifi-wrap">
<div class="wifi-top"><a id="wifi-back" class="pbtn" href="configure">${esc(strings.get("configure.wifi.back"))}</a></div>
<div class="card">
<h2>${esc(strings.get("configure.wifi.heading"))}</h2>
<p id="wifi-status" class="muted wifi-status" role="status" aria-live="polite">${esc(strings.get("configure.wifi.status.loading"))}</p>
<div id="wifi-notice" class="notice" hidden></div>
<form id="wifi-form" autocomplete="off"$formHidden>
<div class="wifi-row">
<label for="wifi-network">${esc(strings.get("configure.wifi.network.label"))}</label>
<div class="wifi-inline">
<select id="wifi-network" name="network"></select>
<button id="wifi-scan" type="button" class="pbtn">${esc(strings.get("configure.wifi.action.scan"))}</button>
</div>
</div>
<div id="wifi-manual-wrap" hidden>
<div class="wifi-row">
<label for="wifi-ssid">${esc(strings.get("configure.wifi.ssid.label"))}</label>
<input id="wifi-ssid" name="ssid" type="text" autocomplete="off" spellcheck="false" maxlength="32">
</div>
<div class="wifi-row">
<label for="wifi-security">${esc(strings.get("configure.wifi.security.label"))}</label>
<select id="wifi-security" name="security"></select>
</div>
<label id="wifi-hidden-wrap" class="wifi-check" hidden>
<input id="wifi-hidden" type="checkbox">
<span>${esc(strings.get("configure.wifi.hidden.label"))}</span>
</label>
</div>
<div id="wifi-pw-wrap" class="wifi-row" hidden>
<label for="wifi-password">${esc(strings.get("configure.wifi.password.label"))}</label>
<div class="wifi-inline">
<input id="wifi-password" name="password" type="password" autocomplete="off" spellcheck="false" maxlength="63">
<button id="wifi-toggle-pw" type="button" class="pbtn">${esc(strings.get("configure.wifi.action.show_password"))}</button>
</div>
</div>
<div class="wifi-actions">
<button id="wifi-join" type="submit" class="pbtn primary">${esc(strings.get("configure.wifi.action.join"))}</button>
</div>
</form>
</div>
</div>
<script src="assets/configure-wifi.js"></script>"""
}
