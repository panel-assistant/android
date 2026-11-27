package io.panelassistant.android.http

import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.util.HelperClient
import io.ktor.server.routing.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Gives the session `logs` family (protocol 20.4) its captures. Live lines reach Panel Assistant only through it. */
internal fun Route.loggingRoutes(
    logApp: LogCapture?,
    logSystem: LogCapture?,
    systemLogAvailable: () -> Boolean,
) {
    manageTable()?.logSources = LogCaptures(logApp, logSystem, systemLogAvailable)
}

/** The two captures and the one definition of which a `logs` subscriber may follow. */
private class LogCaptures(
    private val app: LogCapture?,
    private val system: LogCapture?,
    private val systemLogAvailable: () -> Boolean,
) : io.panelassistant.android.ManageLogSources {
    override suspend fun select(source: String): io.panelassistant.android.ManageLogSource? {
        val raw = source.endsWith("-raw")
        val capture = when (source.removeSuffix("-raw")) {
            "app" -> app
            "system" -> if (withContext(Dispatchers.IO) { systemLogAvailable() }) system else null
            else -> null
        } ?: return null
        return LogCaptureSource(capture, raw)
    }
}

/** System logs require an authenticated helper that advertises LOGCAT. */
internal fun systemLogReadable(): Boolean = systemLogReadable(HelperClient::send)

internal fun systemLogReadable(send: (String) -> String?): Boolean =
    send("LOGCATCAPS") == "LOGCATCAPS 1"

/** A capture as the `logs` family's source: its backlog, then its live lines. */
private class LogCaptureSource(private val capture: LogCapture, private val raw: Boolean) : io.panelassistant.android.ManageLogSource {
    override fun backlog(): List<String> = capture.initialBacklog(raw = raw)

    /** Holds a viewer lease, so subscribers count against the capture's viewer limit. */
    override fun follow(onLine: (String) -> Unit): AutoCloseable? {
        val lease = (capture.admitViewer() as? LogCapture.ViewerAdmission.Accepted)?.lease ?: return null
        val subscription = capture.subscribe(raw, onLine)
        return AutoCloseable {
            runCatching { subscription.close() }
            runCatching { lease.close() }
        }
    }
}
