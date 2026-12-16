package io.panelassistant.android

import android.content.Context
import android.view.View
import android.webkit.WebView

/**
 * The page host the dashboard shows Home Assistant in. The system WebView is one; a build with a bundled
 * engine supplies another. The activity holds one at a time, and the instance itself is the renderer's
 * identity: callbacks are compared with `===` against the activity's current surface.
 *
 * Members keep WebView's names where WebView already has the right behaviour, so the system surface is a
 * WebView and needs no forwarding for them.
 */
internal interface DashboardSurface {
    /** What the activity places on screen. */
    val view: View

    /** The page now shown, or null before the first load. */
    fun getUrl(): String?

    fun loadUrl(url: String)

    fun reload()

    /** Replace the page with [html], with no base URL: the empty page in the panel's background, say. */
    fun showHtml(html: String)

    /** Run [js] in the main frame. [result], when given, receives the value encoded as JSON. */
    fun evaluate(js: String, result: ((String?) -> Unit)?)

    fun clearHistory()

    /** This surface's session history: the page URLs, oldest first, and the index of the current one. */
    fun history(): SurfaceHistory

    fun setInitialScale(scaleInPercent: Int)

    fun pauseTimers()

    fun resumeTimers()

    fun destroy()
}

internal data class SurfaceHistory(val urls: List<String>, val currentIndex: Int)

/** The system WebView as a dashboard surface: one object, so a WebView callback's view is the surface. */
internal open class SystemDashboardSurface(context: Context) : WebView(context), DashboardSurface {
    override val view: View get() = this

    override fun showHtml(html: String) = loadDataWithBaseURL(null, html, "text/html", "utf-8", null)

    override fun evaluate(js: String, result: ((String?) -> Unit)?) =
        evaluateJavascript(js, result?.let { callback -> android.webkit.ValueCallback<String> { callback(it) } })

    override fun history(): SurfaceHistory = copyBackForwardList().let { list ->
        SurfaceHistory((0 until list.size).map { list.getItemAtIndex(it).url }, list.currentIndex)
    }
}
