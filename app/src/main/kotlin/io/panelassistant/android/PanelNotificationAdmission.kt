package io.panelassistant.android

import android.webkit.JavascriptInterface
import io.panelassistant.android.panelassistant.PanelNotification
import org.json.JSONObject
import java.util.UUID

/** One-use execution admission remains live while the renderer reconciles the native HA item. */
internal class PanelNotificationAdmission {
    private data class Request(
        val current: () -> Boolean,
        val complete: ((Boolean) -> Unit)?,
        var taken: Boolean = false,
    )
    private val pending = LinkedHashMap<String, Request>()

    fun issue(current: () -> Boolean): String = issue(current, null)

    @Synchronized fun issue(current: () -> Boolean, complete: ((Boolean) -> Unit)?): String {
        while (pending.size >= 8) pending.remove(pending.keys.first())?.complete?.invoke(false)
        return UUID.randomUUID().toString().also { pending[it] = Request(current, complete) }
    }

    @JavascriptInterface
    @Synchronized fun take(token: String): Boolean {
        val request = pending[token] ?: return false
        if (request.taken) return false
        if (!request.current()) { pending.remove(token); return false }
        if (request.complete == null) pending.remove(token) else request.taken = true
        return true
    }

    @JavascriptInterface
    @Synchronized fun current(token: String): Boolean = pending[token]?.let { it.taken && it.current() } == true

    @JavascriptInterface
    fun finish(token: String, accepted: Boolean) {
        val request = synchronized(this) { pending.remove(token) } ?: return
        request.complete?.invoke(accepted && request.taken && request.current())
    }

    @Synchronized fun revoke(token: String) { pending.remove(token) }
    fun revokeAll() {
        val retired = synchronized(this) { pending.values.toList().also { pending.clear() } }
        retired.forEach { it.complete?.invoke(false) }
    }

    fun script(token: String, notification: PanelNotification): String =
        "(function(){var n=window.__panelNotifications,a=window.__panelNotificationAdmission;" +
            "if(!n||!a||a.take(${JSONObject.quote(token)})!==true)return false;" +
            "Promise.resolve(n.show(${notification.json()},function(){return a.current(${JSONObject.quote(token)})===true;}))" +
            ".then(function(ok){a.finish(${JSONObject.quote(token)},ok===true);},function(){a.finish(${JSONObject.quote(token)},false);});return true;})()"
}
