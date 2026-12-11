package io.panelassistant.android.http

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.GuidedSetupPresence
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

internal fun Route.setupRoutes(state: () -> SetupState) = ops {
    post("/setup/attest") {
        state().attest()
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    post("/setup/identity") {
        state().confirmIdentity()
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    post("/setup/home-dashboard") {
        if (!state().chooseHomeDashboard()) {
            call.respondText("configuration commit failed\n", status = HttpStatusCode.InternalServerError)
            return@post
        }
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }
    if (!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) post("/setup/entity-filter") {
        if (!state().answerEntityFilter()) {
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
            // A read-only grant observes setup while REST is off; presence affects recovery scheduling.
            if (call.origin.readOnly) return@get call.refuseRestOptOut()
            GuidedSetupPresence.noteHeartbeat(android.os.SystemClock.elapsedRealtime())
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
