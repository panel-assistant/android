package io.panelassistant.android.http

import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.util.HelperClient
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun Route.loggingRoutes(
    logApp: LogCapture?,
    logSystem: LogCapture?,
    logWebView: LogCapture?,
    systemLogAvailable: () -> Boolean,
    admitActiveRead: suspend (ApplicationCall) -> Boolean,
    observeRestApiOptOut: (() -> Unit) -> AutoCloseable = { AutoCloseable {} },
) {
    val captures = LogCaptures(logApp, logSystem, logWebView, systemLogAvailable)
    // The `logs` subscription family follows the capture the stream below would serve (protocol 20.4).
    manageTable()?.logSources = captures
    // Live log tail as Server-Sent Events (?source=app|system|webview). Feeds the Logs tab;
    // also curl-able (`curl -N .../api/v1/logs/stream`). Lines are pre-redacted.
    get("/logs/stream") {
        if (admitActiveRead(call)) handleLogStream(call, captures, observeRestApiOptOut)
    }
}

/** What a log viewer's `source` selects: its capture, or the stream's refusal of it. */
private sealed interface LogSelection {
    class Selected(val capture: LogCapture, val raw: Boolean) : LogSelection
    class Refused(val status: HttpStatusCode, val text: String) : LogSelection
}

/** The three captures and the one definition of which a viewer may follow, for the stream and the `logs` family. */
private class LogCaptures(
    private val app: LogCapture?,
    private val system: LogCapture?,
    private val webView: LogCapture?,
    private val systemLogAvailable: () -> Boolean,
) : io.panelassistant.android.ManageLogSources {
    suspend fun selection(source: String): LogSelection {
        val raw = source.endsWith("-raw")
        val capture = when (source.removeSuffix("-raw")) {
            "app" -> app
            "system" -> if (withContext(Dispatchers.IO) { systemLogAvailable() }) system else {
                return LogSelection.Refused(HttpStatusCode.ServiceUnavailable, "system log needs a LOGCAT helper\n")
            }
            "webview" -> webView
            else -> return LogSelection.Refused(HttpStatusCode.BadRequest, "unknown source '$source' (app|system|webview)\n")
        } ?: return LogSelection.Refused(HttpStatusCode.NotFound, "log viewer unavailable\n")
        return LogSelection.Selected(capture, raw)
    }

    override suspend fun select(source: String): io.panelassistant.android.ManageLogSource? =
        (selection(source) as? LogSelection.Selected)?.let { LogCaptureSource(it.capture, it.raw) }
}

/** System logs require an authenticated helper that advertises LOGCAT. */
internal fun systemLogReadable(): Boolean = systemLogReadable(HelperClient::send)

internal fun systemLogReadable(send: (String) -> String?): Boolean =
    send("LOGCATCAPS") == "LOGCATCAPS 1"

// ---- live log stream (SSE) ----

/** Tail a [LogCapture] to the client as Server-Sent Events. Backlog first (ring snapshot while
 *  capture is already running for the shipper / another viewer, else a one-shot `logcat -d`
 *  dump), then live lines. A per-connection drop-oldest channel means a stalled browser can
 *  never back-pressure the capture; a 15s `: ping` comment detects dead peers so the
 *  subscription (and with it the logcat subprocess) is released. Opting out of REST ends a LAN stream
 *  that depends on the opt-in; loopback and read-only grants do not depend on it. */
private suspend fun handleLogStream(
    call: ApplicationCall,
    captures: LogCaptures,
    observeRestApiOptOut: (() -> Unit) -> AutoCloseable,
) {
    val origin = HttpOpCall(call).origin
    // Opting out of REST ends a LAN stream that depends on the opt-in (loopback and read-only grants do not). Watch
    // before anything slow (the system-log probe, the backlog read), then check the grant once: an opt-out at any
    // point after admission ends the stream.
    val revoked = CompletableDeferred<Unit>()
    val optOut = if (origin.isLoopback || origin.readOnly) null else observeRestApiOptOut { revoked.complete(Unit) }
    if (optOut != null && !origin.admitsExecution()) revoked.complete(Unit)
    try {
        serveLogStream(call, captures, revoked)
    } finally {
        optOut?.close()
    }
}

private suspend fun serveLogStream(call: ApplicationCall, captures: LogCaptures, revoked: CompletableDeferred<Unit>) {
    val selected = when (val selection = captures.selection(call.request.queryParameters["source"] ?: "app")) {
        is LogSelection.Selected -> selection
        is LogSelection.Refused -> {
            call.respondText(selection.text, status = selection.status)
            return
        }
    }
    val cap = selected.capture
    val viewer = when (val admission = cap.admitViewer()) {
        is LogCapture.ViewerAdmission.Accepted -> admission.lease
        LogCapture.ViewerAdmission.CapacityExceeded -> {
            call.response.headers.append("Retry-After", "5")
            call.respondText("too many live log viewers\n", status = HttpStatusCode.TooManyRequests)
            return
        }
        LogCapture.ViewerAdmission.Unavailable -> {
            call.respondText("log viewer unavailable\n", status = HttpStatusCode.ServiceUnavailable)
            return
        }
    }
    try {
        // Backlog BEFORE subscribing: a few ms of lines can fall in the gap, which beats the visible
        // duplicates the opposite order produces (the dump overlaps the live stream's first lines).
        val backlog = withContext(Dispatchers.IO) { cap.initialBacklog(raw = selected.raw) }
        if (revoked.isCompleted) {
            return call.respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)
        }
        val chan = Channel<String>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val sub = cap.subscribe(selected.raw) { chan.trySend(it) }
        try {
            call.response.headers.append("Cache-Control", "no-cache")
            call.respondTextWriter(ContentType.Text.EventStream) {
                coroutineScope {
                    val output = launch {
                        for (line in backlog) write(logSseEvent(line))
                        flush()
                        while (true) {
                            val line = withTimeoutOrNull(15_000) { chan.receive() }
                            // Nothing leaves after an opt-out, even before this stream is torn down.
                            if (revoked.isCompleted) break
                            write(if (line == null) ": ping\n\n" else logSseEvent(line))
                            flush()
                        }
                    }
                    select<Unit> {
                        // The subscription and viewer go at once, even while a write to a stalled client is still
                        // blocked: the capture stops feeding this stream, and stops altogether if nothing else reads it.
                        revoked.onAwait {
                            runCatching { sub.close() }
                            runCatching { viewer.close() }
                            output.cancel()
                        }
                        output.onJoin {}
                    }
                }
            }
        } finally {
            runCatching { sub.close() }
            chan.close()
        }
    } finally {
        runCatching { viewer.close() }
    }
}

/** The app log capture as the `logs` family's source: the stream's backlog, then its live lines. */
private class LogCaptureSource(private val capture: LogCapture, private val raw: Boolean) : io.panelassistant.android.ManageLogSource {
    override fun backlog(): List<String> = capture.initialBacklog(raw = raw)

    /** Holds a viewer lease like a stream does, so subscribers count against the same viewer limit. */
    override fun follow(onLine: (String) -> Unit): AutoCloseable? {
        val lease = (capture.admitViewer() as? LogCapture.ViewerAdmission.Accepted)?.lease ?: return null
        val subscription = capture.subscribe(raw, onLine)
        return AutoCloseable {
            runCatching { subscription.close() }
            runCatching { lease.close() }
        }
    }
}
