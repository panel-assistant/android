package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Route.screenshotRoutes(
    screenshots: ScreenshotCache,
    capture: () -> ByteArray?,
    screenOff: () -> Boolean,
    admitActiveRead: suspend (OpCall) -> Boolean,
) = ops {
    // Live panel screenshot via root `screencap` (LAN-only like the rest of this surface).
    // Embedded scaled in the info page + linkable full-size; also usable as an HA camera
    // still_image_url. The card asks for ?cached=1 first so it can show the last successful
    // capture immediately, then requests a fresh image in the background. A successful live
    // capture atomically replaces the app-private placeholder; failed captures leave it intact.
    get("/screenshot.png", name = "screenshot") {
        if (!admitActiveRead(call)) return@get
        val cachedId = call.request.queryParameters["cached"]
        if (cachedId != null) {
            val cached = withContext(Dispatchers.IO) { screenshots.read(cachedId) }
            // A picture never changes under its id, but a missing or damaged one can come back with the next capture.
            call.response.headers.append("Cache-Control", if (cached != null) "private, max-age=31536000, immutable" else "no-store")
            if (cached != null) call.respondBytes(cached, ContentType.Image.PNG)
            else call.respondText("screenshot-unavailable\n", status = HttpStatusCode.ServiceUnavailable)
            return@get
        }
        call.response.headers.append("Cache-Control", "no-store")
        val png = withContext(Dispatchers.IO) { capture() }
        if (png != null && png.isNotEmpty()) {
            withContext(Dispatchers.IO) { screenshots.store(png) }?.let {
                call.response.headers.append("X-ha-paneld-Screenshot-Id", it)
            }
            call.respondBytes(png, ContentType.Image.PNG)
        } else {
            // The Dashboard tells its reader about a dark screen; everything else reads the status.
            val reason = if (screenOff()) "screenshot-screen-off\n" else "screenshot-unavailable\n"
            call.respondText(reason, status = HttpStatusCode.ServiceUnavailable)
        }
    }
}
