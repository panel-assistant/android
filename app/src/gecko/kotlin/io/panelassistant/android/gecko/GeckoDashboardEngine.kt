package io.panelassistant.android.gecko

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.webkit.WebViewFeature
import io.panelassistant.android.BundledDashboardEngine
import io.panelassistant.android.DashboardActivity
import io.panelassistant.android.DashboardSurface
import io.panelassistant.android.DashboardSurfaceEvents
import io.panelassistant.android.WebViewFeatureProbe
import org.json.JSONObject
import org.mozilla.geckoview.WebExtension

/** GeckoView as the dashboard's engine. */
internal object GeckoDashboardEngine : BundledDashboardEngine {
    override val engine = "gecko"
    override val version: String = org.mozilla.geckoview.BuildConfig.MOZILLA_VERSION
    override val description = "GeckoView $version"

    /** The two capabilities the dashboard needs, which GeckoView always provides through its bridge. */
    override val features = WebViewFeatureProbe {
        it == WebViewFeature.DOCUMENT_START_SCRIPT || it == WebViewFeature.WEB_MESSAGE_LISTENER
    }

    override fun createSurface(context: Context, events: DashboardSurfaceEvents): DashboardSurface =
        GeckoDashboardSurface(context, events)

    override fun setDebugging(enabled: Boolean) = BundledGeckoRuntime.setDebugging(enabled)
}

/**
 * The built-in extension every Gecko surface's bridge runs on, and its background port, which registers
 * each surface's document-start set. Main thread only.
 */
internal object GeckoBridgeExtension {
    private const val TAG = DashboardActivity.TAG
    private val main = Handler(Looper.getMainLooper())
    private val extension = MadeOnce<WebExtension>()
    private var background: WebExtension.Port? = null
    private val pendingBackground = mutableListOf<JSONObject>()
    private val registered = mutableMapOf<String, (set: String, error: String?) -> Unit>()
    private val restarted = mutableMapOf<String, () -> Unit>()
    private var connectedBefore = false

    /**
     * Tell [surface] when the extension's background page starts again. Its registrations died with the
     * old page, and an answer still owed for one will never come, so each surface registers its set afresh.
     */
    fun onRestart(surface: String, action: () -> Unit) { restarted[surface] = action }

    /**
     * Run [action] once the extension is installed, or with null when it could not be: nothing waits on
     * an install that failed, and the next call tries again.
     */
    fun whenReady(context: Context, action: (WebExtension?) -> Unit) {
        if (!extension.await(action)) return
        val runtime = BundledGeckoRuntime.get(context)
        runtime.webExtensionController
            .ensureBuiltIn("resource://android/assets/panel-gecko/", "dashboard@panelassistant.io")
            .accept({ installed ->
                main.post {
                    if (installed == null) Log.e(TAG, "GeckoView dashboard bridge did not install")
                    else installed.setMessageDelegate(backgroundDelegate, "background")
                    extension.finished(installed)
                }
            }, { error ->
                main.post {
                    Log.e(TAG, "GeckoView dashboard bridge failed to install", error)
                    extension.finished(null)
                }
            })
    }

    /** Register [codes] for [surface], replacing its previous set; [done] hears the outcome. */
    fun register(surface: String, set: String, matches: List<String>, codes: List<String>, done: (String, String?) -> Unit) {
        registered[surface] = done
        post(
            JSONObject().put("op", "register").put("surface", surface).put("set", set)
                .put("matches", org.json.JSONArray(matches)).put("codes", org.json.JSONArray(codes)),
        )
    }

    fun unregister(surface: String) {
        registered.remove(surface)
        restarted.remove(surface)
        post(JSONObject().put("op", "unregister").put("surface", surface))
    }

    private fun post(message: JSONObject) {
        background?.postMessage(message) ?: run { pendingBackground += message }
    }

    private val backgroundDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    val reply = message as? JSONObject ?: return
                    main.post {
                        val surface = reply.optString("surface")
                        if (reply.optString("op") == "withdrawn") return@post
                        val error = if (reply.optString("op") == "failed") reply.optString("error") else null
                        registered[surface]?.invoke(reply.optString("set"), error)
                    }
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    main.post { if (background === port) background = null }
                }
            })
            main.post {
                background = port
                if (connectedBefore) {
                    Log.w(TAG, "GeckoView dashboard bridge restarted; registering ${restarted.size} surface(s) again")
                    // What was queued for the old page is superseded by each surface's fresh registration.
                    pendingBackground.removeAll { it.optString("op") == "register" }
                }
                pendingBackground.toList().also { pendingBackground.clear() }.forEach(port::postMessage)
                if (connectedBefore) restarted.values.toList().forEach { it() }
                connectedBefore = true
            }
        }
    }
}
