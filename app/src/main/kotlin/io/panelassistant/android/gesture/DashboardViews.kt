package io.panelassistant.android.gesture

import org.json.JSONObject

/**
 * Next and previous view for the view gestures. The open dashboard's views are read from Home Assistant's own
 * frontend in the page ([READ_JS]); the step is chosen here, so the choice is testable without a WebView.
 */
internal object DashboardViews {
    /**
     * Finds Home Assistant's Lovelace root through the open shadow roots and returns, as JSON, the location's
     * path and each view's URL segment (its `path`, else its index) with whether it is a subview, which view
     * tabs leave out. Null when no Lovelace dashboard is showing.
     */
    const val READ_JS = """(function(){try{
var q=[document],n=0,root=null;
while(q.length&&n<4000&&!root){var e=q.shift();n++;
 var f=e.querySelector&&e.querySelector('hui-root');if(f){root=f;break}
 var all=e.querySelectorAll?e.querySelectorAll('*'):[];
 for(var i=0;i<all.length;i++){if(all[i].shadowRoot)q.push(all[i].shadowRoot)}}
var v=root&&root.lovelace&&root.lovelace.config&&root.lovelace.config.views;
if(!v)return null;
return JSON.stringify({path:location.pathname,views:v.map(function(x,i){return x&&x.path?String(x.path):String(i)}),
 sub:v.map(function(x){return !!(x&&x.subview)})});
}catch(e){return null}})()"""

    /**
     * The path of the view [step] places from the current one (1 = next, -1 = previous), wrapping round and
     * skipping subviews; null when [read] (READ_JS's answer) has fewer than two views to move between.
     */
    fun step(read: String?, step: Int): String? {
        val json = read?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val path = json.optString("path").trim('/').split('/')
        val views = json.optJSONArray("views") ?: return null
        val sub = json.optJSONArray("sub")
        val dashboard = path.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val shown = (0 until views.length()).filter { sub?.optBoolean(it) != true }.map { views.getString(it) }
        if (shown.size < 2) return null
        val current = path.getOrNull(1)?.let(shown::indexOf)?.takeIf { it >= 0 } ?: 0
        return "/$dashboard/${shown[Math.floorMod(current + step, shown.size)]}"
    }
}
