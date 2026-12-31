package io.panelassistant.android.dashboard

import io.panelassistant.android.control.BuiltinDashboard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * The slowest cards on the view the built-in dashboard shows, measured only when asked. The page does the work
 * (`assets/card-costs.js`) and answers over the dashboard bridge; nothing is installed or kept between requests.
 */
internal object CardCosts {
    const val ASSET = "card-costs.js"
    const val NOT_SHOWN = "not_shown"
    const val BUSY = "busy"
    const val FAILED = "failed"
    /** The page usually stops after ten seconds, and gives up by itself after thirty. */
    private const val TIMEOUT_MS = 45_000L

    private val one = Mutex()
    /** The request being answered: its number, which the page sends back, and who waits for it. */
    @Volatile private var waiting: Pair<Int, CompletableDeferred<JSONObject>>? = null
    private var runs = 0

    /** `{"cards":[{type,name,ms}]}`, slowest first, or `{"error":…}`. */
    suspend fun measure(script: String, timeoutMs: Long = TIMEOUT_MS): JSONObject {
        if (!one.tryLock()) return error(BUSY)
        try {
            val answer = CompletableDeferred<JSONObject>()
            val run = ++runs
            waiting = run to answer
            if (!BuiltinDashboard.runInPage("$script($run)")) return error(NOT_SHOWN)
            return withTimeoutOrNull(timeoutMs) { answer.await() } ?: error(FAILED)
        } finally {
            waiting = null
            one.unlock()
        }
    }

    /** The page's answer, or null when it is not one. */
    fun parse(payload: JSONObject?): Answer? = result(payload)?.let { Answer(payload!!.optInt("run"), it) }

    data class Answer(val run: Int, val result: JSONObject)

    private fun result(payload: JSONObject?): JSONObject? {
        payload ?: return null
        if (payload.has("error")) return error(if (payload.opt("error") == NOT_SHOWN) NOT_SHOWN else FAILED)
        val rows = payload.optJSONArray("cards")?.takeIf { it.length() <= 10 } ?: return null
        val cards = JSONArray()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: return null
            val ms = row.optDouble("ms").takeIf { it.isFinite() && it >= 0.0 } ?: return null
            cards.put(JSONObject().put("type", row.optString("type").take(80)).put("name", row.optString("name").take(80)).put("ms", ms))
        }
        return JSONObject().put("cards", cards)
    }

    /** An answer to a request that is over is dropped, so a retry cannot be given the earlier one's figures. */
    fun answered(answer: Answer) { waiting?.takeIf { it.first == answer.run }?.second?.complete(answer.result) }

    private fun error(code: String) = JSONObject().put("error", code)
}
