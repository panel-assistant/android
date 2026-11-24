package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.server.routing.Route
import io.panelassistant.android.CommandOrigin

internal fun Route.haAreaRoutes(areaJson: suspend (CommandOrigin) -> String) = ops {
    get("/config/ha-area") {
        call.respondRestRead(areaJson(call.origin), ContentType.Application.Json)
    }
}
