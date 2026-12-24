package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.RestApiAuthorization
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.util.GuardDbProcessAdmission
import io.panelassistant.android.util.isLocalSource
import io.panelassistant.android.util.isLoopbackPeer
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.uri
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey

internal const val READD_SETUP_PROOF_HEADER = "X-Panel-Readd-Setup-Proof"
internal val ReaddSetupRead = AttributeKey<Unit>("ReaddSetupRead")
internal val HttpCommandOrigin = AttributeKey<CommandOrigin>("HttpCommandOrigin")

/** The production HTTP root, also mounted by JVM route tests. */
internal fun Application.paneldRoot(
    allowedHosts: () -> Set<String>,
    setupNeedsUser: () -> Boolean,
    setupRedirectLocation: (ApplicationCall) -> String,
    /** Whether the server manages dashboard entities, so the local entity editor is gone; see [StubEndpoints.gone]. */
    localEntityEditsBlocked: () -> Boolean = { false },
    restApiAuthorization: () -> RestApiAuthorization? = { null },
    restApiProof: RestApiProof = RestApiProof(),
    directPeer: (ApplicationCall) -> String = { it.request.local.remoteAddress },
    goneCounts: GoneCounts = GoneCounts(),
    /** The language of the page a browser gets when it opens the panel by a name the panel does not accept. */
    requestStrings: ((ApplicationCall) -> AppStrings)? = null,
    routes: Route.() -> Unit,
) {
    intercept(ApplicationCallPipeline.Plugins) {
        // Apply privacy and framing headers before any guard can finish the call.
        if (call.request.uri.substringBefore('?') == HA_OAUTH_CALLBACK_PATH) call.noStoreHaOAuth()
        call.response.headers.append("X-Content-Type-Options", "nosniff")
        call.response.headers.append("X-Frame-Options", "DENY")
        call.response.headers.append("Content-Security-Policy", "frame-ancestors 'none'")
        if (!isLocalSource(call.request.origin.remoteAddress)) {
            call.respondText("forbidden\n", status = HttpStatusCode.Forbidden)
            return@intercept finish()
        }
        if (GuardDbProcessAdmission.maintenanceRequired()) {
            call.respondText("guard database maintenance owns this process\n", status = HttpStatusCode.Locked)
            return@intercept finish()
        }
        // A gone page (protocol section 20.8) answers 410 below, after the guards, not the Setup redirect.
        val gone = StubEndpoints.gone(call.request.path(), localEntityEditsBlocked)
        if (!gone && call.request.uri.substringBefore('?') in PaneldServer.WIZARD_REDIRECT_PAGES &&
            call.request.cookies["wiz_escape"] == null && setupNeedsUser()
        ) {
            call.respondRedirect(setupRedirectLocation(call))
            return@intercept finish()
        }
        if (!OriginGuard.allowed(
                call.request.origin.method.value,
                call.request.headers["Origin"],
                call.request.headers["Referer"],
                call.request.headers["Host"],
            )
        ) {
            call.respondText("cross-origin refused\n", status = HttpStatusCode.Forbidden)
            return@intercept finish()
        }
        if (!OriginGuard.hostAllowed(call.request.headers["Host"], allowedHosts())) {
            val strings = requestStrings?.takeIf { call.request.httpMethod == HttpMethod.Get && installFormWantsHtml(call.request.headers["Accept"]) }
            if (strings == null) call.respondText("host not allowed\n", status = HttpStatusCode.Forbidden)
            else respondInstallFormError(call, strings(call), "shell.host_not_allowed", "host not allowed", HttpStatusCode.Forbidden)
            return@intercept finish()
        }
        // Past the guards, a retired path, or the entity editor while the server manages it, is gone.
        if (gone) {
            goneCounts.count(call.request.httpMethod, StubEndpoints.normalize(call.request.path()))
            // An old bookmark of the Entities page opens in a browser: show it the page it would get for any
            // other missing page. Every other caller keeps the JSON body.
            if (requestStrings != null && call.request.path() == "/entities" && call.request.httpMethod == HttpMethod.Get && call.acceptsHtml()) {
                call.respondBrowserNotFound(requestStrings(call), HttpStatusCode.Gone)
                return@intercept finish()
            }
            call.respondText(StubEndpoints.GONE_BODY, ContentType.Application.Json, HttpStatusCode.Gone)
            return@intercept finish()
        }
        val peer = directPeer(call)
        val origin = CommandOrigin.peer(peer)
        val readdProof = call.request.headers[READD_SETUP_PROOF_HEADER]
        if (readdProof != null) {
            val expected = restApiAuthorization()?.readdSetupProof
            if (call.request.httpMethod != HttpMethod.Get || call.request.path() != "/api/v1/setup" ||
                call.request.headers[SETUP_PRESENCE_HEADER] != null || expected == null ||
                !java.security.MessageDigest.isEqual(expected.toByteArray(), readdProof.toByteArray())
            ) {
                call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
                return@intercept finish()
            }
            call.attributes.put(ReaddSetupRead, Unit)
            call.attributes.put(HttpCommandOrigin, origin)
            return@intercept
        }
        val path = StubEndpoints.normalize(call.request.path())
        if (StubEndpoints.admits(call.request.httpMethod, path)) {
            call.attributes.put(HttpCommandOrigin, origin)
            return@intercept
        }
        val state = restApiAuthorization()
        val source = RestApiGate.literal(peer)
        // A valid read proof is single-use even if another grant already admits the request.
        val proved = state != null && restApiProof.accepts(call, source, state, restApiAuthorization)
        val admittedOrigin = when {
            isLoopbackPeer(peer) -> origin
            // A proof authorizes this one updater request; there is no standing grant to check again.
            proved -> origin
            state?.off == true -> {
                val method = call.request.httpMethod
                val read = method == HttpMethod.Get || method == HttpMethod.Head
                if (!read || source == null || state.peers.none { RestApiGate.literal(it) == source }) {
                    call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@intercept finish()
                }
                origin.asReadOnly()
            }
            // The opt-in as it stands now: a write checks it again where it commits.
            else -> origin.withExecutionAdmission { restApiAuthorization()?.off != true }
        }
        call.attributes.put(HttpCommandOrigin, admittedOrigin)
    }
    routing(routes)
}
