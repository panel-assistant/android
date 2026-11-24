package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Route.screenshotRoutes(
    screenshots: ScreenshotCache,
    capture: () -> ByteArray?,
    admitActiveRead: suspend (OpCall) -> Boolean,
) = ops {
    // Live panel screenshot via root `screencap` (LAN-only like the rest of this surface).
    // Embedded scaled in the info page + linkable full-size; also usable as an HA camera
    // still_image_url. The card asks for ?cached=1 first so it can show the last successful
    // capture immediately, then requests a fresh image in the background. A successful live
    // capture atomically replaces the app-private placeholder; failed captures leave it intact.
    get("/screenshot.png", name = "screenshot") {
        if (!admitActiveRead(call)) return@get
        val origin = call.origin
        if (!origin.admitsExecution()) return@get call.refuseRestOptOut()
        val cachedId = call.request.queryParameters["cached"]
        if (cachedId != null) {
            val cached = withContext(Dispatchers.IO) { screenshots.read(cachedId) }
            if (!origin.admitsExecution()) return@get call.refuseRestOptOut()
            call.response.headers.append("Cache-Control", "private, max-age=31536000, immutable")
            if (cached != null) call.respondBytes(cached, ContentType.Image.PNG)
            else call.respondText("screenshot-unavailable\n", status = HttpStatusCode.ServiceUnavailable)
            return@get
        }
        call.response.headers.append("Cache-Control", "no-store")
        val png = withContext(Dispatchers.IO) {
            if (origin.admitsExecution()) capture() else null
        }
        if (!origin.admitsExecution()) return@get call.refuseRestOptOut()
        if (png != null && png.isNotEmpty()) {
            val id = withContext(Dispatchers.IO) {
                synchronized(screenshots) {
                    origin.runIfAdmitted { screenshots.store(png).orEmpty() }
                }
            }
            if (id == null || !origin.admitsExecution()) return@get call.refuseRestOptOut()
            if (id.isNotEmpty()) call.response.headers.append("X-ha-paneld-Screenshot-Id", id)
            call.respondBytes(png, ContentType.Image.PNG)
        } else {
            call.respondText("screenshot-unavailable\n", status = HttpStatusCode.ServiceUnavailable)
        }
    }
}
