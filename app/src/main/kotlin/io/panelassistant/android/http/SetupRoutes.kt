package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

internal fun Route.setupRoutes(state: () -> SetupState) = ops {
    post("/setup/attest") {
        if (!state().attest(call.origin.admitsExecution)) return@post call.refuseRestOptOut()
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    post("/setup/identity") {
        if (!state().confirmIdentity(call.origin.admitsExecution)) return@post call.refuseRestOptOut()
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    post("/setup/home-dashboard") {
        val recorded = state().chooseHomeDashboard(call.origin.admitsExecution) ?: return@post call.refuseRestOptOut()
        if (!recorded) {
            call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
            return@post
        }
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    post("/setup/entity-filter") {
        val recorded = state().answerEntityFilter(call.origin.admitsExecution) ?: return@post call.refuseRestOptOut()
        if (!recorded) {
            return@post call.respondText("entity filter is managed by Panel Assistant\n", status = HttpStatusCode.Conflict)
        }
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    get("/setup") {
        // Deliberately NOT part of /api/v1/status: that endpoint's inputs are
        // root/daemon-backed stale-while-revalidate reads, so a wizard polling every couple
        // of seconds would keep kicking off privileged refreshes for data it never uses.
        // Everything here is an in-memory read, and SetupStateEndpointContractTest pins it.
        // Generic state readers (provisioning, diagnostics, monitoring) must not suppress
        // recovery restarts. Only the wizard UI sends this explicit heartbeat header.
        // One input on every door: the socket and the session carry it as `args.presence`, HTTP as the header.
        val presence = call.args?.optString("presence")?.takeIf(String::isNotEmpty) ?: call.request.headers[SETUP_PRESENCE_HEADER]
        if (presence == SETUP_PRESENCE_ACTIVE) {
            // Paired HTTP reads can observe setup while REST is off. Presence affects recovery scheduling.
            val admit = if (call.http != null) call.origin.admitsRestExecution else call.origin.admitsExecution
            if (!state().noteGuidedPresence(admit)) return@get call.refuseRestOptOut()
        }
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val body = if (call.http?.attributes?.contains(ReaddSetupRead) == true) {
            "{\"complete\":${state().setupComplete()}}"
        } else {
            state().setupJourneyJson()
        }
        call.respondText(body, ContentType.Application.Json)
    }
}
