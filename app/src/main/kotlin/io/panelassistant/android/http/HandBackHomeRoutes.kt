package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.withHomeCustody
import io.panelassistant.android.control.TameController
import io.panelassistant.android.control.HandBackHomeController
import io.panelassistant.android.control.handBackHomeController
import io.panelassistant.android.control.HandBackHomePolicy
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.util.AndroidInput
import io.panelassistant.android.util.Json
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The way out of a tamed panel.
 *
 * These two routes are deliberately in their own file rather than inline beside `post("/tame")`: the source
 * slice `TameReenableRouteTest` pins runs from `post("/tame")` to `get("/tame/suggest")` and would otherwise
 * swallow anything added between them, and an extracted `Route.xxxRoutes(dependencies)` is the only shape in
 * this codebase that a real `testApplication` can exercise end to end.
 */
internal data class HandBackHomeRouteDependencies(
    /** Packages this panel's device profile names as ones ha-paneld tames on this hardware. */
    val profileKnownPackages: () -> Set<String>,
    val handBack: (Set<String>, () -> Boolean) -> HandBackHomeController.Result?,
    /** Record that something outside the app disabled `pkg`, so hand-back can reverse it later. */
    val recordTamed: (String, () -> Boolean) -> HandBackHomePolicy.RecordOutcome?,
    val restoreVendorBrightness: () -> String = { "untouched" },
)


internal fun Route.handBackHomeRoutes(dependencies: HandBackHomeRouteDependencies) {
    route("/api/v1") { ops {
        /**
         * Give the panel its own home screen back.
         *
         * Takes no parameters on purpose: what may be re-enabled is decided entirely from the panel's own
         * ownership records and device profile, never from anything a caller names. A caller who could name
         * packages could enable something ha-paneld never disabled, which is the one thing this must not do.
         */
        post("/hand-back-home", name = PanelAssistantTransportProtocol.MANAGE_HAND_BACK_HOME) {
            val profileKnown = withContext(Dispatchers.IO) { dependencies.profileKnownPackages() }
            val result = withContext(Dispatchers.IO) {
                if (!call.origin.admitsExecution()) return@withContext null
                dependencies.handBack(profileKnown, call.origin.admitsExecution)
            } ?: return@post call.refuseRestOptOut()
            when (result) {
                is HandBackHomeController.Result.Refused -> call.respondText(
                    """{"ok":false,"error":${Json.str(refusalCode(result.reason))}""" +
                        result.originalHome?.let { ""","original_home":${Json.str(it)}""" }.orEmpty() + "}",
                    ContentType.Application.Json,
                    // A refusal here is a panel state, not a malformed request: nothing was changed and the
                    // caller's next move is to fix the panel, so this is 409 rather than 400.
                    HttpStatusCode.Conflict,
                )
                is HandBackHomeController.Result.Done -> {
                    val vendorBrightness = withContext(Dispatchers.IO) { dependencies.restoreVendorBrightness() }
                    if (vendorBrightness == "unrestored") {
                        call.respondText(
                            """{"ok":false,"error":"vendor-brightness-unrestored"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.Conflict,
                        )
                        return@post
                    }
                    val outcome = result.outcome
                    call.respondText(
                        buildString {
                            append("""{"ok":""").append(outcome.complete)
                            append(""","restored":""").append(jsonArray(outcome.restored))
                            append(""","adopted":""").append(jsonArray(outcome.adopted))
                            append(""","outstanding":""").append(jsonArray(outcome.outstanding))
                            // Present only when the role genuinely moved, so a caller can key removal on the
                            // field existing rather than on parsing a Boolean it might misread.
                            outcome.homeHandedTo?.let {
                                append(""","home_handed_to":""").append(Json.str(it))
                            }
                            outcome.homeTarget?.let {
                                append(""","home_target":""").append(Json.str(it))
                            }
                            append(",\"vendor_brightness\":").append(Json.str(vendorBrightness))
                            append("}")
                        },
                        ContentType.Application.Json,
                        HttpStatusCode.OK,
                    )
                }
            }
        }

        /**
         * Record that the host provisioner disabled a package over adb.
         *
         * `pm disable-user` run from a laptop leaves no trace on the panel, so without this the panel cannot
         * know which vendor packages it is entitled to hand back — and the vendor launcher is exactly the one
         * whose absence strands the device.
         */
        post("/tame/record") {
            val parameters = receiveBoundedFormParameters(call) ?: return@post
            val pkg = parameters["pkg"]?.trim().orEmpty()
            if (pkg.isEmpty() || !AndroidInput.isPackage(pkg)) {
                call.respondText(
                    """{"ok":false,"error":"bad-package"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
                return@post
            }
            val outcome = withContext(Dispatchers.IO) {
                if (!call.origin.admitsExecution()) return@withContext null
                dependencies.recordTamed(pkg, call.origin.admitsExecution)
            } ?: return@post call.refuseRestOptOut()
            val status = when (outcome) {
                HandBackHomePolicy.RecordOutcome.RECORDED -> HttpStatusCode.OK
                // Not an error the caller can fix by retrying differently: the panel simply will not claim a
                // package it cannot see was disabled by a user action.
                HandBackHomePolicy.RecordOutcome.NOT_DISABLED -> HttpStatusCode.Conflict
                HandBackHomePolicy.RecordOutcome.UNKNOWN -> HttpStatusCode.ServiceUnavailable
                HandBackHomePolicy.RecordOutcome.FAILED -> HttpStatusCode.ServiceUnavailable
            }
            call.respondText(
                """{"ok":${outcome == HandBackHomePolicy.RecordOutcome.RECORDED},""" +
                    """"result":${Json.str(outcome.name.lowercase().replace('_', '-'))}}""",
                ContentType.Application.Json,
                status,
            )
        }
    } }
}

/**
 * Wire the hand-back routes to this panel's real taming state.
 *
 * The device profile is what authorises adopting a package carrying no ownership marker, so it is read
 * from the active profile here rather than accepted from a caller: a panel may only hand back the vendor
 * apps its own hardware profile names.
 */
internal fun handBackHomeDependencies(
    config: Config,
    tameController: () -> TameController,
    profileKnownPackages: () -> Set<String>,
    setHome: (String) -> Boolean,
    ownPackage: () -> String,
): HandBackHomeRouteDependencies =
    HandBackHomeRouteDependencies(
        profileKnownPackages = profileKnownPackages,
        handBack = { profileKnown, admit ->
            var denied = false
            val result = handBackHomeController(
                config = config,
                tame = tameController(),
                setHome = setHome,
                ownPackage = ownPackage(),
                clearDesiredState = {
                    withHomeCustody {
                        config.synchronizedTransaction {
                            // First durable effect. Once this succeeds the handback must finish in owner order.
                            denied = !admit()
                            !denied && config.clearHandBackDesiredState()
                        }
                    }
                },
            ).handBack(profileKnown)
            result.takeUnless { denied }
        },
        restoreVendorBrightness = {
            synchronized(io.panelassistant.android.platform.LocalRpcVendorScreen.CUSTODY_LOCK) {
                config.profile?.vendorService?.let {
                    io.panelassistant.android.platform.LocalRpcVendorScreen(it.port, config.vendorBrightnessCustody())
                        .restoreBrightness()
                } ?: config.vendorBrightnessCustody().let { custody ->
                    val state = custody.read()
                    when (state) {
                        null, "pending", "restored:untouched" ->
                            if (custody.write("restored:untouched")) "untouched" else "unrestored"
                        "unknown", "restoring:unknown" ->
                            if (custody.write("restoring:unknown")) "unknown" else "unrestored"
                        else -> "unrestored"
                    }
                }
            }
        },
        recordTamed = { pkg, admit ->
            tameController().recordExternallyTamed(pkg) { persistMarker ->
                config.synchronizedTransaction {
                    if (!admit()) return@synchronizedTransaction null
                    if (!persistMarker()) return@synchronizedTransaction false
                    // A package outside the desired set would be restored on the next reconcile.
                    runCatching {
                        val desired = config.tameVendorPackages
                        if (pkg !in desired) config.setTameVendorPackages((desired + pkg).joinToString(" "))
                    }
                    true
                }
            }
        },
    )

private fun refusalCode(reason: HandBackHomePolicy.Refusal): String = when (reason) {
    HandBackHomePolicy.Refusal.OWNERSHIP_UNREADABLE -> "ownership-unreadable"
    HandBackHomePolicy.Refusal.PACKAGE_STATE_UNKNOWN -> "package-state-unknown"
    HandBackHomePolicy.Refusal.NO_REPLACEMENT_HOME -> "no-replacement-home"
    HandBackHomePolicy.Refusal.ORIGINAL_HOME_MISSING -> "original-home-missing"
}

private fun jsonArray(values: List<String>): String =
    values.joinToString(prefix = "[", postfix = "]") { Json.str(it) }
