package io.panelassistant.android

import android.webkit.JavascriptInterface
import io.panelassistant.android.panelassistant.PanelNotification
import org.json.JSONObject
import java.util.UUID

/** One-use admission at JavaScript execution, rather than when WebView queues the evaluation.
 * Tokens carry no content or credentials and authorize only the immediately following show call. */
internal class PanelNotificationAdmission {
    private val pending = LinkedHashMap<String, () -> Boolean>()

    @Synchronized fun issue(current: () -> Boolean): String {
        while (pending.size >= 8) pending.remove(pending.keys.first())
        return UUID.randomUUID().toString().also { pending[it] = current }
    }

    @JavascriptInterface
    fun take(token: String): Boolean = synchronized(this) { pending.remove(token)?.invoke() == true }

    @Synchronized fun revoke(token: String) { pending.remove(token) }
    @Synchronized fun revokeAll() { pending.clear() }

    fun script(token: String, notification: PanelNotification): String =
        "(function(){var n=window.__panelNotifications,a=window.__panelNotificationAdmission;" +
            "return !!n&&!!a&&a.take(${JSONObject.quote(token)})===true&&n.show(${notification.json()})===true;})()"
}
