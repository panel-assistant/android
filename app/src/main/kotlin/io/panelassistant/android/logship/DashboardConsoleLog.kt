package io.panelassistant.android.logship

import android.util.Log

/**
 * The dashboard's browser console, written to the app's own log with each message's real level.
 *
 * Without this, WebView writes every console message to logcat as `chromium` at INFO, errors included, so
 * a level floor of WARNING hides every console error. Logged here instead, a console error is an ERROR
 * record of the app source: it reaches the panel's Logs page, Panel Assistant's Logs tab and
 * its log destination under [TAG], through the same capture and redaction as every other app line, and needs
 * no root, no WebView debugging and no relay.
 */
internal object DashboardConsoleLog {
    const val TAG = "webview/console"
    private const val MAX_TEXT_CHARS = 4_096
    private val NEWLINES = Regex("\r\n|\r|\n")

    /** The log priority for a console level, by `ConsoleMessage.MessageLevel` name. */
    fun priority(level: String): Int = when (level) {
        "ERROR" -> Log.ERROR
        "WARNING" -> Log.WARN
        "DEBUG" -> Log.DEBUG
        else -> Log.INFO
    }

    /** One line: newlines folded so a stack trace stays one record, bounded, with the script location. */
    fun text(message: String, sourceId: String?, line: Int): String {
        val location = sourceId?.takeIf(String::isNotBlank)?.let { if (line > 0) "$it:$line" else it }
        val flat = message.replace(NEWLINES, " ⏎ ").let {
            if (it.length > MAX_TEXT_CHARS) it.take(MAX_TEXT_CHARS) + "…" else it
        }
        return if (location == null) flat else "$flat ($location)"
    }

    /** Logs one console message. The caller returns true, so WebView does not log it again as `chromium`. */
    fun log(
        level: String,
        message: String,
        sourceId: String?,
        line: Int,
        println: (Int, String, String) -> Unit = { priority, tag, text -> Log.println(priority, tag, text) },
    ) = println(priority(level), TAG, text(message, sourceId, line))
}
