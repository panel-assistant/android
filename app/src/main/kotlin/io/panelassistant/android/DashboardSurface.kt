package io.panelassistant.android

import android.content.Context
import android.net.Uri
import android.view.View
import android.webkit.WebView
import androidx.webkit.WebViewCompat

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

    /** Run [done] once the document as it now stands can be drawn, so a cover lifted then shows it. */
    fun whenDrawable(done: () -> Unit)

    /** Stop rendering while the screen is dark; [onResume] starts it again. */
    fun onPause()

    fun onResume()

    fun pauseTimers()

    fun resumeTimers()

    fun destroy()

    /**
     * Run [source] at the start of every document from [origins], in every frame, before the page's own scripts,
     * after the scripts added before it. Takes effect from the next document; [SurfaceScript.remove] likewise.
     */
    fun addDocumentStartScript(source: String, origins: Set<String>): SurfaceScript

    /**
     * Give pages from [origins] a global object [name] whose `postMessage` reaches [listener], with a reply
     * channel back to that document. Takes effect from the next document.
     */
    fun addMessageListener(name: String, origins: Set<String>, listener: SurfaceMessageListener)

    fun removeMessageListener(name: String)

    /** Withdraw an object an earlier owner of this engine may have given pages under [name]. */
    fun removeJavascriptInterface(name: String)

    /** Whether this engine offers [feature], named as androidx.webkit's `WebViewFeature` names it. */
    fun supports(feature: String): Boolean

    /** Let each document read the owner's microphone mute synchronously as it starts. */
    fun exposeMicrophoneState(state: PageMicrophoneState)

    /** Give pages the notification admission's synchronous calls; false when this engine cannot. */
    fun exposeNotificationAdmission(admission: PanelNotificationAdmission): Boolean
}

/**
 * What a dashboard surface reports, whichever engine draws it. A surface is created with one, owned by
 * the renderer generation it was built for.
 */
internal interface DashboardSurfaceEvents {
    /** The renderer died; [release] frees the dead surface's engine resources. */
    fun gone(surface: DashboardSurface, crashed: Boolean, release: () -> Unit)

    /** Whether [url] may load; for a main frame, said before the load begins. */
    fun loadAllowed(surface: DashboardSurface, url: String, mainFrame: Boolean): Boolean

    fun pageStarted(surface: DashboardSurface, url: String)

    /** The new page is drawn; the previous one no longer is. */
    fun pageShown(surface: DashboardSurface, url: String)

    /** The page's address changed without a page load: a link or history change inside the frontend. */
    fun historyChanged(surface: DashboardSurface, url: String)

    fun pageFinished(surface: DashboardSurface)

    /** The main-frame load failed; [description] is the engine's reason. */
    fun loadFailed(surface: DashboardSurface, description: String)

    /** The address being opened is a file, not a page: the page on screen stays. */
    fun fileArrived(surface: DashboardSurface)

    /** The page asked to show [message] with an OK button; [done] ends the call. */
    fun alert(surface: DashboardSurface, message: String, done: () -> Unit)

    /** The page asked to confirm [message]; [answer] ends the call. */
    fun confirm(surface: DashboardSurface, message: String, answer: (Boolean) -> Unit)

    /** A page of the surface asked to capture media. */
    fun captureRequested(surface: DashboardSurface, request: CaptureRequest)
}

/**
 * A page's request to capture media, whichever engine asked. [resources] are WebView's
 * `PermissionRequest.RESOURCE_*` names, and the engine applies the answer. Requests are equal when
 * they are the engine's same request, so a cancellation finds the one it withdraws.
 */
internal interface CaptureRequest {
    /** The asking page's origin. */
    val origin: String
    val resources: Array<String>
    fun grant(resources: Array<String>)
    fun deny()
}

/** An engine bundled with this build, which draws the dashboard in place of the system WebView. */
internal interface BundledDashboardEngine {
    /** The engine's short name, as Panel Assistant's status names it: `gecko`. */
    val engine: String

    /** The engine's own version: for GeckoView, the Firefox version it was built from. */
    val version: String

    /** The engine and its version, as the panel's pages and logs name it. */
    val description: String

    /** What this engine offers, answered without the system WebView. */
    val features: WebViewFeatureProbe

    fun createSurface(context: Context, events: DashboardSurfaceEvents): DashboardSurface

    /** Opens or closes this engine's DevTools socket, as the system WebView's follows network ADB. */
    fun setDebugging(enabled: Boolean)
}

/** The engine that draws the dashboard in this process: the bundled one when this build has it. */
internal object DashboardEngine {
    val bundled: BundledDashboardEngine? get() = bundledDashboardEngine

    /** What the dashboard's engine offers, for checks made before a surface exists. */
    val features: WebViewFeatureProbe get() = bundled?.features ?: SystemWebViewFeatureProbe
}

internal fun interface SurfaceScript {
    fun remove()
}

internal fun interface SurfaceReply {
    fun postMessage(message: String)
}

internal fun interface SurfaceMessageListener {
    fun onMessage(surface: DashboardSurface, data: String?, sourceOrigin: Uri, isMainFrame: Boolean, reply: SurfaceReply)
}

internal data class SurfaceHistory(val urls: List<String>, val currentIndex: Int)

/** The system WebView as a dashboard surface: one object, so a WebView callback's view is the surface. */
internal open class SystemDashboardSurface(context: Context) : WebView(context), DashboardSurface {
    override val view: View get() = this

    // An answer owed by the page can arrive after its WebView is destroyed, and act on it. The engine ignores most
    // calls then, but refuses a visual-state callback, and older ones run the AndroidX calls on freed native state.
    private var destroyed = false

    override fun destroy() {
        destroyed = true
        super.destroy()
    }

    override fun showHtml(html: String) = loadDataWithBaseURL(null, html, "text/html", "utf-8", null)

    override fun evaluate(js: String, result: ((String?) -> Unit)?) =
        evaluateJavascript(js, result?.let { callback -> android.webkit.ValueCallback<String> { callback(it) } })

    override fun history(): SurfaceHistory = copyBackForwardList().let { list ->
        SurfaceHistory((0 until list.size).map { list.getItemAtIndex(it).url }, list.currentIndex)
    }

    override fun addDocumentStartScript(source: String, origins: Set<String>): SurfaceScript {
        if (destroyed) return SurfaceScript {}
        val handler = WebViewCompat.addDocumentStartJavaScript(this, source, origins)
        return SurfaceScript { if (!destroyed) handler.remove() }
    }

    // One listener per name on this WebView, so the callback's view is always this surface.
    override fun addMessageListener(name: String, origins: Set<String>, listener: SurfaceMessageListener) {
        if (destroyed) return
        WebViewCompat.addWebMessageListener(this, name, origins) { _, message, sourceOrigin, isMainFrame, reply ->
            listener.onMessage(this, message.data, sourceOrigin, isMainFrame) { reply.postMessage(it) }
        }
    }

    override fun removeMessageListener(name: String) {
        if (!destroyed) WebViewCompat.removeWebMessageListener(this, name)
    }

    override fun whenDrawable(done: () -> Unit) {
        if (destroyed) return
        postVisualStateCallback(0, object : VisualStateCallback() {
            override fun onComplete(requestId: Long) = done()
        })
    }

    override fun supports(feature: String) = webViewFeatureSupported(feature)

    override fun exposeMicrophoneState(state: PageMicrophoneState) = addJavascriptInterface(state, PAGE_MICROPHONE_STATE)

    override fun exposeNotificationAdmission(admission: PanelNotificationAdmission): Boolean {
        addJavascriptInterface(admission, "__panelNotificationAdmission")
        return true
    }
}
