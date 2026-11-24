package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

internal fun Route.haAreaRoutes(areaJson: suspend (CommandOrigin) -> String) = ops {
    get("/config/ha-area") {
        call.respondText(areaJson(call.origin), ContentType.Application.Json)
    }
}
