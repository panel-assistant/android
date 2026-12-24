package io.panelassistant.android.http

import io.panelassistant.android.PanelTokens
import io.panelassistant.android.i18n.Strings as AppStrings
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText

/** The start of the script-free result pages: their language, base and title. */
internal fun resultPageHead(locale: String, title: String): String =
    "<!doctype html><html lang=\"${esc(locale)}\"><base href=\"/\"><meta charset=utf-8><title>${esc(title)}</title>"

/** Browser form failures get a localized, escaped mini-page; API callers retain the stable legacy token. */
internal suspend fun respondInstallFormError(
    call: OpCall,
    strings: AppStrings,
    key: String,
    machineText: String,
    status: HttpStatusCode,
) {
    if (!installFormWantsHtml(call.request.headers["Accept"])) {
        call.respondText("$machineText\n", status = status)
        return
    }
    call.respondText(
        resultPageHead(strings.requestedLocale, strings.get(key)) + "<body style='font-family:system-ui;background:${PanelTokens.Page.BACKGROUND};color:${PanelTokens.Page.TEXT};padding:20px'>" +
            esc(strings.get(key)) + "</body>",
        ContentType.Text.Html,
        status,
    )
}

internal suspend fun respondInstallFormError(
    call: ApplicationCall,
    strings: AppStrings,
    key: String,
    machineText: String,
    status: HttpStatusCode,
) = respondInstallFormError(call.op(), strings, key, machineText, status)
