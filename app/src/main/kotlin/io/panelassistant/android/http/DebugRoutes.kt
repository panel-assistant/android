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
        if (!call.origin.admitsExecution()) return@get call.refuseRestOptOut()
        call.respondInspectionStatus(if (CdpRelay.running) "started" else "off")
    }
    post("/inspect/start") {
        val admit = call.origin.admitsExecution
        val status = synchronized(inspectLock) {
            when {
                !admit() -> null
                isStopping() -> "off"
                else -> CdpRelay.start(appContext, admit)
            }
        }
        call.respondInspectionStatus(status)
    }
    post("/inspect/stop") {
        val admit = call.origin.admitsExecution
        val stopped = synchronized(inspectLock) {
            if (admit()) CdpRelay.stop(admit) else null
        } ?: return@post call.refuseRestOptOut()
        call.respondInspectionStatus(if (stopped) "off" else "failed")
    }
}

private suspend fun OpCall.respondInspectionStatus(status: String?) {
    if (status == null || !origin.admitsExecution()) return refuseRestOptOut()
    val body = inspectJson(status)
    if (!origin.admitsExecution()) return refuseRestOptOut()
    respondText(body, ContentType.Application.Json)
}

private fun inspectJson(status: String): String =
    """{"running":${CdpRelay.running},"port":${CdpRelay.PORT},"status":"$status"}"""
