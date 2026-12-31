package io.panelassistant.android.dashboard

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * What live video on the built-in dashboard costs this panel: the streams the page reports
 * (`assets/video-streams.js`) and the CPU every process that draws the dashboard takes, as
 * [io.panelassistant.android.http.PerfReader] samples it. It decides one thing, whether to warn.
 */
object VideoCost {
    /** One playing camera stream; [card] is the title, entity or type of the card it plays in. */
    data class Stream(val card: String, val width: Int, val height: Int, val fps: Int, val codec: String, val kbps: Int)

    /**
     * Percent of the whole panel's CPU, all cores together. Android draws a page in several processes, and
     * no single one shows what a video costs: [app] composites, [page] is the browser's own renderer,
     * [codec] decodes, and [screen] puts the result on the display.
     */
    data class Stack(val app: Double, val page: Double, val codec: Double, val screen: Double) {
        val total: Double get() = app + page + codec + screen

        internal fun json(): String =
            """{"app":${tenth(app)},"page":${tenth(page)},"codec":${tenth(codec)},"screen":${tenth(screen)},"total":${tenth(total)}}"""

        private fun tenth(value: Double) = Math.round(value * 10) / 10.0
    }

    private const val MAX_STREAMS = 8
    /** The page reports every ten seconds, so a report this old is from a page that is gone or asleep. */
    private const val STALE_MS = 30_000L
    /** Two camera streams on a four-core panel measured 50 to 60; the same on an eight-core one about 25. */
    internal const val WARN_PERCENT = 40.0
    internal const val CLEAR_PERCENT = 30.0
    internal const val SUSTAINED_MS = 120_000L

    private var streams: List<Stream> = emptyList()
    private var reportedAt = 0L
    private var overSince: Long? = null
    private var warned: Int? = null

    @Synchronized fun report(playing: List<Stream>, now: Long = SystemClock.elapsedRealtime()) {
        // Video that starts again is judged afresh.
        if (playing.isEmpty() || !playing(now)) clear()
        streams = playing
        reportedAt = now
    }

    @Synchronized fun playing(now: Long): Boolean = streams.isNotEmpty() && now - reportedAt < STALE_MS

    /** The CPU of one sampled interval, or null when it could not be measured. */
    @Synchronized internal fun sampled(stack: Stack?, now: Long) {
        // The lower limit only keeps a warning that is already up; before that, one reading under the higher starts again.
        val limit = if (warned == null) WARN_PERCENT else CLEAR_PERCENT
        if (stack == null || !playing(now) || stack.total < limit) return clear()
        val since = overSince ?: now.also { overSince = it }
        if (now - since >= SUSTAINED_MS) warned = Math.round(stack.total).toInt()
    }

    /** The share of the panel's CPU to warn about, or null when there is nothing to warn about. */
    @Synchronized fun warning(now: Long = SystemClock.elapsedRealtime()): Int? = warned.takeIf { playing(now) }

    @Synchronized internal fun streamsJson(now: Long = SystemClock.elapsedRealtime()): String =
        JSONArray(if (!playing(now)) emptyList<JSONObject>() else streams.map {
            JSONObject().put("card", it.card).put("width", it.width).put("height", it.height)
                .put("fps", it.fps).put("codec", it.codec).put("kbps", it.kbps)
        }).toString()

    @Synchronized internal fun reset() { streams = emptyList(); reportedAt = 0L; clear() }

    private fun clear() { overSince = null; warned = null }

    /** The page's report, or null when it is not one. */
    internal fun parse(payload: JSONObject?): List<Stream>? {
        val rows = payload?.optJSONArray("streams")?.takeIf { it.length() <= MAX_STREAMS } ?: return null
        return List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: return null
            fun number(name: String) = row.optInt(name).coerceIn(0, 1_000_000)
            Stream(
                row.optString("card").take(80), number("width"), number("height"), number("fps"),
                row.optString("codec").take(16), number("kbps"),
            )
        }
    }

    private val CODEC = Regex("""^media\.\w*codec|(^|\.)(c2|omx)[@-]""")

    /** [deltas] are each process's CPU ticks in the interval and [total] the whole panel's, idle included. */
    internal fun stackOf(deltas: Map<Int, Long>, names: Map<Int, String>, appPackage: String?, total: Long): Stack {
        fun share(matches: (String) -> Boolean) =
            deltas.entries.filter { names[it.key]?.let(matches) == true }.sumOf { it.value } * 100.0 / total
        return Stack(
            app = share { it == appPackage },
            // The helper names a process by its command line, or by the last 15 characters of it.
            page = share { ":sandboxe" in it || "cessService" in it },
            codec = share(CODEC::containsMatchIn),
            screen = share { it.endsWith("surfaceflinger") || "hardware.graphics.c" in it },
        )
    }
}
