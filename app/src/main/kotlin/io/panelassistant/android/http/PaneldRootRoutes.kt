package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.RestApiAuthorization
import io.panelassistant.android.util.GuardDbProcessAdmission
import io.panelassistant.android.util.isLocalSource
import io.panelassistant.android.util.isLoopbackPeer
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.uri
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import java.util.concurrent.atomic.AtomicLong

internal const val READD_SETUP_PROOF_HEADER = "X-Panel-Readd-Setup-Proof"
internal val ReaddSetupRead = AttributeKey<Unit>("ReaddSetupRead")
internal val HttpCommandOrigin = AttributeKey<CommandOrigin>("HttpCommandOrigin")

/** The production HTTP root, also mounted by JVM route tests. */
internal fun Application.paneldRoot(
    allowedHosts: () -> Set<String>,
    setupNeedsUser: () -> Boolean,
    setupRedirectLocation: (ApplicationCall) -> String,
    /** Whether only the stub serves (protocol section 20.8); see [StubEndpoints]. */
    uiRoutesClosed: () -> Boolean = { false },
    localEntityEditsBlocked: () -> Boolean = { false },
    restApiAuthorization: () -> RestApiAuthorization? = { null },
    restApiProof: RestApiProof = RestApiProof(),
    directPeer: (ApplicationCall) -> String = { it.request.local.remoteAddress },
    goneCounts: GoneCounts = GoneCounts(),
    observeRestApi: (() -> Unit) -> AutoCloseable = { AutoCloseable {} },
    serializeAdmission: (() -> Unit) -> Unit = { it() },
    routes: Route.() -> Unit,
) {
    val restEpoch = AtomicLong()
    val restObserver = observeRestApi { restEpoch.incrementAndGet() }
    monitor.subscribe(ApplicationStopped) { restObserver.close() }
    // Every direct read answer leaves through here, so a LAN read admitted under a REST grant answers only while that
    // grant lives: a grant withdrawn while the handler read (and REST turned on again before it answered) refuses the
    // answer, whatever the route gathered. Writes check the grant at their own commit and then report truthfully what
    // landed, so their answers pass. Loopback keeps its own authority, and grants that never lapse (proved and
    // recorded Home Assistant reads) always release.
    sendPipeline.intercept(ApplicationSendPipeline.Before) {
        val method = call.request.httpMethod
        if (method != HttpMethod.Get && method != HttpMethod.Head) return@intercept
        val origin = call.attributes.getOrNull(HttpCommandOrigin) ?: return@intercept
        if (origin.isLoopback || origin.admitsExecution()) return@intercept
        proceedWith(TextContent(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden))
    }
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
        val gone = StubEndpoints.gone(call.request.httpMethod, call.request.path(), uiRoutesClosed(), localEntityEditsBlocked)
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
            call.respondText("host not allowed\n", status = HttpStatusCode.Forbidden)
            return@intercept finish()
        }
        // Protocol sections 20.7 and 20.8: past the guards, a path the stub does not serve is gone.
        if (gone) {
            goneCounts.count(call.request.httpMethod, StubEndpoints.normalize(call.request.path()))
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
        val epoch = restEpoch.get()
        // A later opt-in admits new requests. It cannot revive one from an earlier grant.
        fun restOrigin(initiallyAllowed: Boolean = true) = origin.withExecutionAdmission(
            admit = { initiallyAllowed && restApiAuthorization()?.off != true && restEpoch.get() == epoch },
            serialize = serializeAdmission,
        )
        val path = StubEndpoints.normalize(call.request.path())
        if (StubEndpoints.admits(call.request.httpMethod, path)) {
            val stubOrigin = if (path == StubEndpoints.PANEL_OAUTH_START) {
                restOrigin(initiallyAllowed = restApiAuthorization()?.off != true)
            } else origin
            call.attributes.put(HttpCommandOrigin, stubOrigin)
            return@intercept
        }
        val state = restApiAuthorization()
        val source = RestApiGate.literal(peer)
        // A valid read proof is single-use even if another grant already admits the request.
        val proved = state != null && restApiProof.accepts(call, source, state, restApiAuthorization)
        val admittedOrigin = when {
            isLoopbackPeer(peer) -> origin
            proved -> origin.withExecutionAdmission(admit = { true }, admitRest = { false })
            state?.off == true -> {
                val method = call.request.httpMethod
                val read = method == HttpMethod.Get || method == HttpMethod.Head
                if (!read || source == null || state.peers.none { RestApiGate.literal(it) == source }) {
                    call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
                    return@intercept finish()
                }
                origin.withExecutionAdmission(admit = { true }, admitRest = { false })
            }
            else -> restOrigin()
        }
        call.attributes.put(HttpCommandOrigin, admittedOrigin)
    }
    routing(routes)
}
