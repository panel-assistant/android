package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

/**
 * The panel's own report to the developer, sent from its diagnostics: the same intake and the same format as
 * Panel Assistant's support reports (its `support_report.py`), so one triage reads both. The body is the
 * intake's marker line, then every detail as a `path: value` line inside one fence.
 */
internal object PanelSupportReport {
    const val MARKER = "# Panel Assistant support report"
    const val SEND_URL = "https://panel-assistant.io/api/support-report"

    /** The intake refuses a body over 1 MiB; the dump and the log tail are each cut well below it. */
    const val MAX_DIAG_CHARS = 512 * 1024
    const val MAX_LOG_CHARS = 64 * 1024

    /**
     * Connect plus read stays inside the page transport's deadline for this operation (transport.js
     * `LONG_DEADLINE_MS`), so the page never gives up on an upload the intake then stores.
     */
    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 15_000

    /**
     * How long the panel waits for Panel Assistant to upload a report it handed over: Panel Assistant's own
     * upload gives up after 20 s (support_report.py `_SEND_TIMEOUT`), plus the session round trip.
     */
    const val VIA_PANEL_ASSISTANT_TIMEOUT_MS = 30_000L

    private val REFERENCE = Regex("^PA-[1-9][0-9]{5}$")

    /**
     * Send [body] through Panel Assistant when its session takes reports ([viaPanelAssistant] answers an
     * answer to wait for), so the panel needs no internet access of its own; only a panel with no such
     * session uploads it [direct]ly. A report Panel Assistant could not send is not uploaded again here.
     */
    suspend fun send(
        body: String,
        viaPanelAssistant: (String) -> CompletableDeferred<String?>?,
        direct: (String) -> String? = { upload(it) },
    ): String? {
        val handed = viaPanelAssistant(body) ?: return withContext(Dispatchers.IO) { direct(body) }
        return withTimeoutOrNull(VIA_PANEL_ASSISTANT_TIMEOUT_MS) { handed.await() }
            .also { if (it == null) handed.complete(null) }
    }
    private const val MAX_REPLY_BYTES = 4 * 1024

    /** The report as the intake stores it; [details] keep their order. */
    fun render(details: Map<String, Any?>): String =
        "$MARKER\n\n" + fence(detailLines("", details).joinToString("\n"))

    /**
     * The details of one report: who sent it, the panel, its diagnostics dump and its recent log lines. A part
     * that cannot be read becomes a line saying so, and the report still goes.
     */
    fun details(
        appVersion: String,
        appBuild: Int,
        panel: Map<String, Any?>,
        diagnostics: () -> String,
        logs: () -> List<String>,
    ): Map<String, Any?> = linkedMapOf(
        "report" to mapOf("kind" to "panel_app"),
        "panel_app" to linkedMapOf("version" to appVersion, "build" to appBuild),
        "panel" to panel,
        "panel_diagnostics" to captured("diagnostics") { diagnostics().takeLast(MAX_DIAG_CHARS) },
        "panel_logs" to captured("log lines") { logs().joinToString("\n").takeLast(MAX_LOG_CHARS) },
    )

    private fun captured(what: String, read: () -> String): Map<String, Any?> = try {
        linkedMapOf("status" to "captured", "text" to read())
    } catch (e: Exception) {
        linkedMapOf("status" to "unavailable", "reason" to "The $what could not be read: ${e.javaClass.simpleName}")
    }

    /**
     * Send [body] to the intake. The reference (`PA-` and six digits) on a 201, or null for anything else:
     * offline, a timeout, another status, a redirect (never followed: the page names this one endpoint) or a
     * reply without a valid reference.
     */
    fun upload(body: String, url: String = SEND_URL): String? {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return try {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "text/markdown; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                if (connection.responseCode != HttpURLConnection.HTTP_CREATED) return null
                val reply = connection.inputStream.use { input ->
                    val buffer = ByteArray(MAX_REPLY_BYTES)
                    var read = 0
                    while (read < buffer.size) {
                        val n = input.read(buffer, read, buffer.size - read)
                        if (n < 0) break
                        read += n
                    }
                    String(buffer, 0, read, Charsets.UTF_8)
                }
                JSONObject(reply).optString("id").takeIf(REFERENCE::matches)
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    internal fun detailLines(path: String, value: Any?): List<String> = when {
        value is Map<*, *> && value.isNotEmpty() ->
            value.entries.flatMap { (key, item) -> detailLines(if (path.isEmpty()) "$key" else "$path.$key", item) }
        value is List<*> && value.isNotEmpty() ->
            value.flatMapIndexed { index, item -> detailLines("$path[$index]", item) }
        else -> {
            val escaped = (value?.toString() ?: "null").replace("\r", "\\r")
            if ('\n' in escaped) listOf("$path:") + escaped.split('\n').map { "  $it" } else listOf("$path: $escaped")
        }
    }

    internal fun fence(details: String): String {
        val longest = Regex("`+").findAll(details).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longest + 1))
        return "${fence}text\n$details\n$fence"
    }
}

/**
 * `POST /api/v1/support-report` (`support_report`): build this panel's report and send it to the developer.
 * Answers `{"id": "PA-NNNNNN"}`, or 502 `{"error": "send_failed"}` so the page keeps the owner on the
 * diagnostics dump to share by hand.
 */
internal fun Route.supportReportRoutes(
    report: () -> String,
    send: suspend (String) -> String?,
) = ops {
    post("/support-report") {
        val reference = send(withContext(Dispatchers.IO) { report() })
        call.response.headers.append("Cache-Control", "no-store")
        if (reference == null) {
            call.respondText("{\"error\":\"send_failed\"}", ContentType.Application.Json, HttpStatusCode.BadGateway)
        } else {
            call.respondText(JSONObject().put("id", reference).toString(), ContentType.Application.Json)
        }
    }
}
