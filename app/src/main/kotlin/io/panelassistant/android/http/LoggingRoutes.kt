package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.util.HelperClient
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.BufferedByteWriteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun Route.loggingRoutes(
    logApp: LogCapture?,
    logSystem: LogCapture?,
    logWebView: LogCapture?,
    systemLogAvailable: () -> Boolean,
    admitActiveRead: suspend (ApplicationCall) -> Boolean,
    observeRestApiOptOut: (() -> Unit) -> AutoCloseable,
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
 *  subscription (and with it the logcat subprocess) is released. */
private suspend fun handleLogStream(
    call: ApplicationCall,
    captures: LogCaptures,
    observeRestApiOptOut: (() -> Unit) -> AutoCloseable,
) {
    val origin = HttpOpCall(call).origin
    val revoked = CompletableDeferred<Unit>()
    // Loopback and independently authorized REST-off reads do not depend on the opt-in.
    val observer = if (!origin.isLoopback && origin.admitsRestExecution()) {
        observeRestApiOptOut { revoked.complete(Unit) }
    } else null
    try {
        serveLogStream(call, captures, origin, revoked)
    } finally {
        observer?.close()
    }
}

private suspend fun serveLogStream(
    call: ApplicationCall,
    captures: LogCaptures,
    origin: CommandOrigin,
    revoked: CompletableDeferred<Unit>,
) = coroutineScope {
    val selected = when (val selection = captures.selection(call.request.queryParameters["source"] ?: "app")) {
        is LogSelection.Selected -> selection
        is LogSelection.Refused -> {
            call.respondText(selection.text, status = selection.status)
            return@coroutineScope
        }
    }
    val cap = selected.capture
    val viewer = when (val admission = origin.runIfAdmitted(cap::admitViewer)) {
        is LogCapture.ViewerAdmission.Accepted -> admission.lease
        LogCapture.ViewerAdmission.CapacityExceeded -> {
            call.response.headers.append("Retry-After", "5")
            call.respondText("too many live log viewers\n", status = HttpStatusCode.TooManyRequests)
            return@coroutineScope
        }
        LogCapture.ViewerAdmission.Unavailable -> {
            call.respondText("log viewer unavailable\n", status = HttpStatusCode.ServiceUnavailable)
            return@coroutineScope
        }
        null -> {
            call.refuseRevokedLogStream()
            return@coroutineScope
        }
    }
    try {
        // Backlog before subscribe avoids duplicate lines across the dump and live follower.
        val loading = async { runInterruptible(Dispatchers.IO) { cap.initialBacklog(raw = selected.raw) } }
        val backlog = select {
            revoked.onAwait {
                loading.cancel()
                null
            }
            loading.onAwait { it }
        }
        if (backlog == null) {
            viewer.close()
            call.refuseRevokedLogStream()
            return@coroutineScope
        }
        val chan = Channel<String>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val sub = origin.runIfAdmitted { cap.subscribe(selected.raw) { chan.trySend(it) } }
        if (sub == null) {
            chan.close()
            call.refuseRevokedLogStream()
            return@coroutineScope
        }
        try {
            call.response.headers.append("Cache-Control", "no-cache")
            call.respondBytesWriter(ContentType.Text.EventStream.withCharset(Charsets.UTF_8)) {
                val sink = this
                coroutineScope {
                    val output = launch {
                        for (line in backlog) {
                            if (!sink.writeAdmittedEvent(origin, logSseEvent(line))) return@launch
                        }
                        while (true) {
                            val line = withTimeoutOrNull(15_000) { chan.receive() }
                            if (!sink.writeAdmittedEvent(origin, if (line == null) ": ping\n\n" else logSseEvent(line))) {
                                return@launch
                            }
                        }
                    }
                    select<Unit> {
                        revoked.onAwait {
                            viewer.close()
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

private suspend fun ApplicationCall.refuseRevokedLogStream() =
    respondText(RestApiGate.OFF_BODY, ContentType.Application.Json, HttpStatusCode.Forbidden)

/** Take the short policy lock only while handing an event to Ktor's write buffer. Flush can
 * suspend on a slow peer, so the revocation signal must be able to cancel it independently. */
@OptIn(InternalAPI::class)
private suspend fun ByteWriteChannel.writeAdmittedEvent(origin: CommandOrigin, event: String): Boolean {
    val bytes = event.toByteArray(Charsets.UTF_8)
    origin.runIfAdmitted {
        writeBuffer.write(bytes)
        // CIO's buffered channel can publish immediately. The suspend call below still applies backpressure.
        (this as? BufferedByteWriteChannel)?.flushWriteBuffer()
        Unit
    } ?: return false
    flush()
    return true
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
