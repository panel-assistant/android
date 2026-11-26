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
     * the tag and its NUL, then the text and its NUL. Text beyond that is cut without a marker. `Log.println`
     * hands liblog the text as JNI modified UTF-8, so the budget counts those bytes ([androidBytes]).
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
     * One redacted line within [MAX_TEXT_BYTES]. A page can print any amount, so the text is first cut to the
     * size of one log line, the input every other captured line gives the redaction pass, then redacted
     * before newlines are folded, so a secret split across lines is still found; then folded so a stack trace
     * stays one record, and the message shortened (never the script location) with a marker, at a character
     * boundary. The location ends the line as ` at <url> line <n>`: the space keeps the line number out of a
     * redacted query value, at capture too.
     */
    fun text(message: String, sourceId: String?, line: Int, redact: (String) -> String = LogCapture::redact): String {
        val location = sourceId?.takeIf(String::isNotBlank)
            ?.let { " at " + bounded(fold(redact(cut(it, MAX_LOCATION_BYTES))), MAX_LOCATION_BYTES) + if (line > 0) " line $line" else "" }
            .orEmpty()
        return bounded(fold(redact(cut(message, MAX_TEXT_BYTES))), MAX_TEXT_BYTES - androidBytes(location)) + location
    }

    /** Logs one console message. The caller returns true, so WebView does not log it again as `chromium`. */
    fun log(
        level: String,
        message: String,
        sourceId: String?,
        line: Int,
        redact: (String) -> String = LogCapture::redact,
        println: (Int, String, String) -> Unit = { priority, tag, text -> Log.println(priority, tag, text) },
    ) = println(priority(level), TAG, text(message, sourceId, line, redact))

    /** At most [units] UTF-16 units, never splitting a pair, marked when anything was cut. */
    private fun cut(text: String, units: Int): String {
        if (text.length <= units) return text
        val end = if (Character.isHighSurrogate(text[units - 1])) units - 1 else units
        return text.substring(0, end) + MARKER
    }

    private fun fold(text: String) = text.replace(NEWLINES, " ⏎ ")

    /** Bytes of [text] in JNI modified UTF-8: NUL is two bytes and each surrogate of a pair is three. */
    internal fun androidBytes(text: String): Int = text.sumOf { char ->
        when {
            char == '\u0000' -> 2
            char < '\u0080' -> 1
            char < '\u0800' -> 2
            else -> 3
        }
    }

    private fun bounded(text: String, maxBytes: Int): String {
        if (androidBytes(text) <= maxBytes) return text
        val budget = maxBytes - androidBytes(MARKER)
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val next = end + Character.charCount(text.codePointAt(end))
            val size = androidBytes(text.substring(end, next))
            if (bytes + size > budget) break
            bytes += size
            end = next
        }
        return text.substring(0, end) + MARKER
    }
}
