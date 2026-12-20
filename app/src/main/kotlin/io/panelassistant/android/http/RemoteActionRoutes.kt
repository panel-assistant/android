package io.panelassistant.android.http

import io.ktor.http.HttpStatusCode

/** Parse and validate one software-navbar action before the control owner admits it. */
internal suspend fun handleRemoteAction(call: OpCall, admit: suspend (String) -> Unit) {
    val parameters = receiveBoundedFormParameters(call) ?: return
    val action = parameters["a"]
    if (action == null || action !in REMOTE_ACTIONS) {
        call.respondText("bad-action\n", status = HttpStatusCode.BadRequest)
        return
    }
    admit(action)
}

/** One renderer-sensitive execution seam shared by the live queue and endpoint behavior tests. */
internal fun executeRemoteDashboardAction(
    action: String,
    dashboardPackage: String,
    launch: (String) -> Unit,
    reload: (String) -> Unit,
    shown: (String) -> Boolean = { false },
    home: (String) -> Unit = reload,
): Boolean = when (action) {
    "dashboard" -> { launch(dashboardPackage); true }
    "reload" -> { reload(dashboardPackage); true }
    // Panel Assistant's one Dashboard button: bring the dashboard forward, or, when it is already in front, send it
    // home (a connected built-in page without a reload; anything else reloads).
    "dashboard_or_reload" -> { if (shown(dashboardPackage)) home(dashboardPackage) else launch(dashboardPackage); true }
    else -> false
}

internal val REMOTE_ACTIONS = setOf(
    "back", "recents", "launcher", "admin_launcher", "dashboard", "reload", "dashboard_or_reload", "reboot", "volup", "voldn",
)
