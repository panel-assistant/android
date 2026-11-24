package io.panelassistant.android.http

import android.content.Context
import io.panelassistant.android.control.CdpRelay
import io.ktor.http.ContentType
import io.ktor.server.routing.Route

internal fun Route.debugInspectionRoutes(
    appContext: Context,
    inspectLock: Any,
    isStopping: () -> Boolean,
) = ops {
    // Explicitly start the root relay for chrome://inspect. The relay starts closed.
    get("/inspect") {
        call.respondText(inspectJson(if (CdpRelay.running) "started" else "off"), ContentType.Application.Json)
    }
    post("/inspect/start") {
        val status = synchronized(inspectLock) {
            if (isStopping()) "off" else CdpRelay.start(appContext)
        }
        call.respondText(inspectJson(status), ContentType.Application.Json)
    }
    post("/inspect/stop") {
        val stopped = synchronized(inspectLock) { CdpRelay.stop() }
        call.respondText(inspectJson(if (stopped) "off" else "failed"), ContentType.Application.Json)
    }
}

private fun inspectJson(status: String): String =
    """{"running":${CdpRelay.running},"port":${CdpRelay.PORT},"status":"$status"}"""
