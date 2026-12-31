package io.panelassistant.android.http

import io.panelassistant.android.Config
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
    val handBack: (Set<String>) -> HandBackHomeController.Result,
    /** Record that something outside the app disabled `pkg`, so hand-back can reverse it later. */
    val recordTamed: (pkg: String) -> HandBackHomePolicy.RecordOutcome,
    val restoreVendorBrightness: () -> String = { "untouched" },
    /** Clear PA-managed WebView launch options after confirmed handover; returns false if cleanup failed. */
    val clearWebViewLaunchOptions: () -> Boolean = { true },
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
            when (val result = withContext(Dispatchers.IO) { dependencies.handBack(profileKnown) }) {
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
                    if (outcome.homeHandedTo != null) {
                        val cleared = withContext(Dispatchers.IO) {
                            runCatching { dependencies.clearWebViewLaunchOptions() }.getOrDefault(false)
                        }
                        if (!cleared) {
                            call.respondText(
                                """{"ok":false,"error":"webview-launch-options-unrestored"}""",
                                ContentType.Application.Json,
                                HttpStatusCode.Conflict,
                            )
                            return@post
                        }
                    }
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
            val outcome = withContext(Dispatchers.IO) { dependencies.recordTamed(pkg) }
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

// A migrated profile may drop its Stargate service but still owe a restore. The original
// Wall Display, X1 and X2 share the launcher package but never declared that service.
private val shellyBrightnessRestoreProfiles = setOf(
    "shelly-wall-display-x2i", "shelly-wall-display-v2", "shelly-wall-display-xl",
    "shelly-wall-display-x1i", "shelly-wall-display-u1", "shelly-wall-display-d1",
)

internal fun vendorBrightnessRestorePort(profile: io.panelassistant.android.device.DeviceProfile?): Int? =
    profile?.vendorService?.port
        ?: profile?.takeIf {
            it.id in shellyBrightnessRestoreProfiles &&
                io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE in it.vendorHomePackages
        }?.let { io.panelassistant.android.platform.SHELLY_STARGATE_RPC_PORT }

/**
 * Wire the hand-back routes to this panel's real taming state.
 *
 * The device profile is what authorises adopting a package carrying no ownership marker, so it is read
 * from the active profile here rather than accepted from a caller: a panel may only hand back the vendor
 * apps its own hardware profile names.
 */
internal fun handBackHomeDependencies(
    config: Config,
    tameController: () -> io.panelassistant.android.control.TameActuators,
    profileKnownPackages: () -> Set<String>,
    setHome: (String) -> Boolean,
    ownPackage: () -> String,
    restorePort: (io.panelassistant.android.device.DeviceProfile?) -> Int? = ::vendorBrightnessRestorePort,
    clearWebViewLaunchOptions: () -> Boolean = { true },
): HandBackHomeRouteDependencies =
    HandBackHomeRouteDependencies(
        profileKnownPackages = profileKnownPackages,
        handBack = { profileKnown ->
            val tame = tameController()
            handBackHomeController(
                config = config,
                tame = tame,
                setHome = setHome,
                ownPackage = ownPackage(),
            ).handBack(profileKnown)
        },
        clearWebViewLaunchOptions = clearWebViewLaunchOptions,
        restoreVendorBrightness = {
            synchronized(io.panelassistant.android.platform.LocalRpcVendorScreen.CUSTODY_LOCK) {
                restorePort(config.profile)?.let { port ->
                    io.panelassistant.android.platform.LocalRpcVendorScreen(port, config.vendorBrightnessCustody())
                        .restoreBrightness()
                } ?: config.vendorBrightnessCustody().let { custody ->
                    val state = custody.read()
                    val optionalStates = listOf(custody.readAutoDim(), custody.readScreenSaver(), custody.readAutoOff())
                    val optionalHasActive = optionalStates.any { saved ->
                        saved != null && saved !in listOf("pending", "untouched", "restored:untouched")
                    }
                    fun fenceOptional(): Boolean =
                        custody.writeAutoDim("restored:untouched") &&
                            custody.writeScreenSaver("restored:untouched") &&
                            custody.writeAutoOff("restored:untouched")
                    if (optionalHasActive) {
                        "unrestored"
                    } else when (state) {
                        null, "pending", "restored:untouched" ->
                            if (custody.write("restored:untouched") && fenceOptional()) "untouched" else "unrestored"
                        "unknown", "restoring:unknown" ->
                            if (custody.write("restoring:unknown") && fenceOptional()) "unknown" else "unrestored"
                        else -> "unrestored"
                    }
                }
            }
        },
        recordTamed = { pkg ->
            val tame = tameController()
            val outcome = tame.recordExternallyTamed(pkg)
            // An ownership marker outside the desired set is what the reconciler restores, so a recorded
            // package has to join the desired set or the next wake would undo the provisioner's work.
            if (outcome == HandBackHomePolicy.RecordOutcome.RECORDED) {
                runCatching {
                    val desired = config.tameVendorPackages.toMutableList()
                    if (pkg !in desired) {
                        desired += pkg
                        config.setTameVendorPackages(desired.joinToString(" "))
                    }
                }
            }
            outcome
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
