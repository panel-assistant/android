package io.panelassistant.android.logship

import android.util.Log

/**
 * The dashboard's browser console, written to the app's own log with each message's real level.
 *
 * Without this, WebView writes every console message to logcat as `chromium` at INFO, errors included, so
 * a level floor of WARNING hides every console error. Logged here instead, a console error is an ERROR
 * record of the app source: it reaches the panel's Logs page, Panel Assistant's Logs tab and
 * its log destination under [TAG], through the same capture as every other app line, and needs
 * no root, no WebView debugging and no relay. The text is redacted before it is written, so logcat itself
 * never holds a secret the page printed.
 */
internal object DashboardConsoleLog {
    const val TAG = "webview/console"

    /**
     * liblog keeps at most 4068 bytes of an entry's payload (`LOGGER_ENTRY_MAX_PAYLOAD`): one priority byte,
     * the tag and its NUL, then the text and its NUL. Text beyond that is cut without a marker.
     */
    internal val MAX_TEXT_BYTES = 4_068 - 1 - (TAG.toByteArray().size + 1) - 1
    private const val MAX_LOCATION_BYTES = 512
    private const val MARKER = "…"
    private val NEWLINES = Regex("\r\n|\r|\n")

    /** The log priority for a console level, by `ConsoleMessage.MessageLevel` name. */
    fun priority(level: String): Int = when (level) {
        "ERROR" -> Log.ERROR
        "WARNING" -> Log.WARN
        "DEBUG" -> Log.DEBUG
        else -> Log.INFO
    }

    /**
     * One redacted line within [MAX_TEXT_BYTES]: newlines folded so a stack trace stays one record, and the
     * message shortened (never the script location) with a marker, at a character boundary.
     */
    fun text(message: String, sourceId: String?, line: Int): String {
        val location = sourceId?.takeIf(String::isNotBlank)
            ?.let { bounded(LogCapture.redact(it), MAX_LOCATION_BYTES) + if (line > 0) ":$line" else "" }
        val suffix = location?.let { " ($it)" }.orEmpty()
        val flat = LogCapture.redact(message.replace(NEWLINES, " ⏎ "))
        return bounded(flat, MAX_TEXT_BYTES - utf8(suffix)) + suffix
    }

    /** Logs one console message. The caller returns true, so WebView does not log it again as `chromium`. */
    fun log(
        level: String,
        message: String,
        sourceId: String?,
        line: Int,
        println: (Int, String, String) -> Unit = { priority, tag, text -> Log.println(priority, tag, text) },
    ) = println(priority(level), TAG, text(message, sourceId, line))

    private fun utf8(text: String) = text.toByteArray().size

    private fun bounded(text: String, maxBytes: Int): String {
        if (utf8(text) <= maxBytes) return text
        val budget = maxBytes - utf8(MARKER)
        val out = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val size = utf8(String(Character.toChars(codePoint)))
            if (bytes + size > budget) break
            out.appendCodePoint(codePoint)
            bytes += size
            index += Character.charCount(codePoint)
        }
        return out.append(MARKER).toString()
    }
}
