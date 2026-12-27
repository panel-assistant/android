package io.panelassistant.android.gecko

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.PermissionRequest
import androidx.core.content.ContextCompat
import io.panelassistant.android.CaptureRequest
import io.panelassistant.android.DashboardActivity
import io.panelassistant.android.DashboardSurface
import io.panelassistant.android.DashboardSurfaceEvents
import io.panelassistant.android.PageMicrophoneState
import io.panelassistant.android.PanelNotificationAdmission
import io.panelassistant.android.SurfaceHistory
import io.panelassistant.android.SurfaceMessageListener
import io.panelassistant.android.SurfaceScript
import io.panelassistant.android.pageMicrophoneMuteJs
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.MediaSource
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.net.URI
import java.util.Locale
import java.util.UUID

/**
 * A dashboard surface drawn by the bundled GeckoView.
 *
 * GeckoView has no per-view document-start scripts or message objects. The surface keeps the ordered
 * scripts and listeners it is given and, before each load it starts, registers them as one ordered set
 * with the bridge extension (registration is runtime-wide, so the set carries its own id). The set's
 * first script, the prelude, gives the page the objects the system WebView would, and tags every message
 * with the set id. A document that started under an older set is reloaded once the current one is in
 * place, so no document runs with a set the app has since changed.
 *
 * Messages arrive over each document's own native port; its sender says the frame's address and whether
 * it is top level, which is what the system WebView's listener reports too.
 */
internal class GeckoDashboardSurface(
    private val context: Context,
    private val events: DashboardSurfaceEvents,
) : DashboardSurface {
    private val main = Handler(Looper.getMainLooper())
    private val id = "surface-" + UUID.randomUUID()
    private val session = GeckoSession()
    private val geckoView = GeckoView(context)
    override val view: View get() = geckoView

    private class Script(val source: String, val origins: Set<String>)
    private class Listener(val origins: Set<String>, val listener: SurfaceMessageListener)

    private val scripts = mutableListOf<Script>()
    private val listeners = linkedMapOf<String, Listener>()
    private var microphone: PageMicrophoneState? = null

    /** The set the bridge extension has registered for this surface, and the loads waiting on one. */
    private val commits = ScriptSetCommits(
        newSet = { UUID.randomUUID().toString() },
        register = ::register,
        // No page can be started with its scripts, so the load failed: the owner retries it as any other.
        failed = { reason ->
            Log.e(TAG, "dashboard scripts not registered: $reason")
            events.loadFailed(this, reason)
        },
    )

    private var extension: WebExtension? = null
    private var url: String? = null
    private var historyList = SurfaceHistory(emptyList(), -1)
    private val questions = TopDocumentQuestions<WebExtension.Port>()
    /**
     * The document a started load is about to replace. The app gives the new page a session of its own when
     * the load starts, while the old page still runs and speaks: what it says then is not the new page's.
     */
    private var leaving: WebExtension.Port? = null
    private var destroyed = false


    // --- Document-start scripts and message objects, committed as one set before a load -------------

    override fun addDocumentStartScript(source: String, origins: Set<String>): SurfaceScript {
        val script = Script(source, origins.toSet())
        scripts += script
        commits.changed()
        return SurfaceScript {
            if (scripts.remove(script)) commits.changed()
        }
    }

    override fun addMessageListener(name: String, origins: Set<String>, listener: SurfaceMessageListener) {
        check(name !in listeners) { "listener $name already added" }
        listeners[name] = Listener(origins.toSet(), listener)
        commits.changed()
    }

    override fun removeMessageListener(name: String) {
        if (listeners.remove(name) != null) commits.changed()
    }

    override fun removeJavascriptInterface(name: String) = Unit

    override fun supports(feature: String) = GeckoDashboardEngine.features.supports(feature)

    /** GeckoView offers no per-document draw callback; the next frame of the view is the nearest. */
    override fun whenDrawable(done: () -> Unit) { view.post(done) }

    override fun exposeMicrophoneState(state: PageMicrophoneState) {
        microphone = state
        commits.changed()
    }

    /** The admission's synchronous calls have no Gecko equivalent yet: notifications stay off. */
    override fun exposeNotificationAdmission(admission: PanelNotificationAdmission) = false

    /** Run [action] with this surface's current set registered, registering it first when it changed. */
    private fun committed(action: () -> Unit) {
        if (!destroyed) commits.run(load = {
            BundledGeckoRuntime.whenAllowlistApplied { if (!destroyed) action() }
        })
    }

    /** Register [set], built from the scripts and listeners as they are now, with the bridge extension. */
    private fun register(set: String, done: (error: String?) -> Unit) {
        val allOrigins = (scripts.flatMap { it.origins } + listeners.values.flatMap { it.origins }).toSortedSet()
        val prelude = context.assets.open("panel-gecko/prelude.js").bufferedReader().use { it.readText() }
            .replace("__SET__", JSONObject.quote(set))
            .replace("__ORIGINS__", JSONArray(allOrigins).toString())
            .replace("__LISTENERS__", JSONObject().apply {
                listeners.forEach { (name, entry) -> put(name, JSONArray(entry.origins.sorted())) }
            }.toString())
            .replace("__MUTED__", microphone?.muted()?.toString() ?: "null")
        val codes = listOf(prelude) + scripts.map { script ->
            // WebView runs a script only for its own origins; a set's match patterns cannot name a port.
            "if(window.__panelGeckoSet!==${JSONObject.quote(set)}||" +
                "${JSONArray(script.origins.sorted())}.indexOf(location.origin)<0)throw 0;\n${script.source}"
        }
        val matches = allOrigins.mapNotNull { origin ->
            runCatching { URI(origin).let { "${it.scheme}://${it.host}/*" } }.getOrNull()
        }.distinct()
        GeckoBridgeExtension.whenReady(context) { installed ->
            if (destroyed) return@whenReady
            if (installed == null) return@whenReady done("the dashboard bridge is unavailable")
            // Here as well as at creation: an install that failed then is retried by this one.
            bind(installed)
            GeckoBridgeExtension.register(id, set, matches, if (matches.isEmpty()) emptyList() else codes) { answered, error ->
                if (answered != set) return@register
                if (error == null) knownSets += set
                done(error)
            }
        }
    }

    /** Hear this surface's page ports through [installed]; once is enough. */
    private fun bind(installed: WebExtension) {
        if (extension != null) return
        extension = installed
        session.webExtensionController.setMessageDelegate(installed, pageDelegate, "page")
    }

    /** The bridge's background page started again with nothing registered: register, then start the page under it. */
    private fun bridgeRestarted() {
        if (destroyed) return
        commits.lost()
        questions.drop()
        committed { if (url != null) session.reload() }
    }

    // --- Page messages ---------------------------------------------------------------------------------

    private val pageDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            port.setDelegate(portDelegate)
        }
    }

    private val portDelegate = object : WebExtension.PortDelegate {
        override fun onPortMessage(message: Any, port: WebExtension.Port) {
            val line = (message as? JSONObject)?.optString("m") ?: return
            main.post { receive(line, port) }
        }

        override fun onDisconnect(port: WebExtension.Port) {
            main.post {
                questions.lost(port)
            }
        }
    }

    private var reloadingStale = false

    /**
     * Every set this surface has registered. A set is replaced for the documents that start after it,
     * as a system WebView's scripts are: a document already running under an earlier one stays live.
     */
    private val knownSets = mutableSetOf<String>()

    /** The set a stale document was last reloaded for: a document still stale under it is not reloaded again. */
    private var staleReloadedFor: String? = null

    private fun receive(line: String, port: WebExtension.Port) {
        if (destroyed) return
        val message = runCatching { JSONObject(line) }.getOrNull() ?: return
        val sender = port.sender
        val topLevel = sender.isTopLevel
        val origin = originOf(sender.url) ?: return
        if (message.optString("s") !in knownSets) {
            // Started under scripts this surface never registered: never answer it, and reload the
            // top-level document once the current set is registered. Once per set: a document that
            // comes back under foreign scripts again is not this surface's to fix by reloading.
            if (topLevel && !reloadingStale && staleReloadedFor != commits.committed) {
                reloadingStale = true
                committed {
                    reloadingStale = false
                    staleReloadedFor = commits.committed
                    session.reload()
                }
            } else if (topLevel && !reloadingStale) {
                Log.w(TAG, "GeckoView document still runs another surface's scripts after a reload")
            }
            return
        }
        when {
            message.has("h") -> if (topLevel) {
                questions.attach(port)
                pushMute()
            }
            message.has("x") -> questions.answer(port, message.optInt("x"), message.optString("r"))
            message.has("n") -> {
                if (port === leaving) return
                val name = message.optString("n")
                val entry = listeners[name] ?: return Unit.also { Log.d(TAG, "GeckoView message for unknown listener $name") }
                if (origin !in entry.origins) return Unit.also { Log.d(TAG, "GeckoView message for $name from $origin refused") }
                entry.listener.onMessage(this, message.optString("m"), Uri.parse(origin), topLevel) { reply ->
                    port.postMessage(JSONObject().put("reply", JSONObject().put("n", name).put("r", reply).toString()))
                }
            }
        }
    }

    /**
     * The registered set carries the mute as it was when registered, and a reload starts a document under
     * the same set. So each top-level document is told the mute as it is now as soon as it announces
     * itself, and again before a capture is granted: no track reaches a page that holds a stale mute.
     */
    private fun pushMute() {
        val muted = microphone?.muted() ?: return
        evaluate(pageMicrophoneMuteJs(muted), null)
    }

    private fun originOf(url: String?): String? = runCatching {
        val uri = URI(requireNotNull(url))
        val port = if (uri.port == -1) "" else ":${uri.port}"
        "${uri.scheme.lowercase()}://${uri.host.lowercase()}$port"
    }.getOrNull()

    /** Whether [url] is a page of the origins this surface's listeners serve. */
    private fun serves(url: String?) = originOf(url)?.let { origin -> listeners.values.any { origin in it.origins } } == true

    override fun evaluate(js: String, result: ((String?) -> Unit)?) = questions.ask(result) { port, id ->
        port.postMessage(JSONObject().put("reply", JSONObject().put("e", id).put("src", js).toString()))
    }

    // --- Navigation ------------------------------------------------------------------------------------

    override fun getUrl(): String? = url

    override fun loadUrl(url: String) = committed { session.loadUri(url) }

    override fun reload() = committed { session.reload() }

    override fun showHtml(html: String) {
        questions.drop()
        session.load(GeckoSession.Loader().data(html, "text/html"))
    }

    override fun clearHistory() = session.purgeHistory()

    override fun history(): SurfaceHistory = historyList

    /**
     * The system WebView's initial scale is device pixels per CSS pixel, in percent. GeckoView takes the
     * same ratio as a preference, for every surface of the runtime; the reload that follows a change of
     * zoom lays the page out with it. Set on the default branch, so nothing outlives the process.
     */
    override fun setInitialScale(scaleInPercent: Int) {
        val ratio = String.format(Locale.US, "%.2f", scaleInPercent / 100.0)
        GeckoPreferenceController.setGeckoPref("layout.css.devPixelsPerPx", ratio, GeckoPreferenceController.PREF_BRANCH_DEFAULT)
            .accept({ }, { error -> Log.w(TAG, "GeckoView dashboard zoom $scaleInPercent% not applied", error) })
    }

    override fun onPause() = session.setActive(false)

    override fun onResume() = session.setActive(true)

    override fun pauseTimers() = session.setActive(false)

    override fun resumeTimers() = session.setActive(true)

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        commits.clear()
        questions.clear()
        GeckoBridgeExtension.unregister(id)
        extension?.let { runCatching { session.webExtensionController.setMessageDelegate(it, null, "page") } }
        runCatching { geckoView.releaseSession() }
        runCatching { session.close() }
    }

    private fun navigation() = object : GeckoSession.NavigationDelegate {
        override fun onLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
            // The app's own loads were decided before they started; the system WebView asks only for others.
            if (request.isDirectNavigation) return GeckoResult.allow()
            if (!events.loadAllowed(this@GeckoDashboardSurface, request.uri, mainFrame = true)) return GeckoResult.deny()
            // This surface has no other window: a link for a new one opens here, as in the system WebView.
            if (request.target != GeckoSession.NavigationDelegate.TARGET_WINDOW_CURRENT) {
                loadUrl(request.uri)
                return GeckoResult.deny()
            }
            // A load the page starts uses the registered set; register the current one first.
            if (commits.settled) return GeckoResult.allow()
            val decision = GeckoResult<AllowOrDeny>()
            commits.run(dropped = { decision.complete(AllowOrDeny.DENY) }) { decision.complete(AllowOrDeny.ALLOW) }
            return decision
        }

        override fun onLocationChange(
            session: GeckoSession,
            url: String?,
            perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
            hasUserGesture: Boolean,
        ) {
            this@GeckoDashboardSurface.url = url
            if (url != null) events.historyChanged(this@GeckoDashboardSurface, url)
        }

        override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
            events.loadFailed(this@GeckoDashboardSurface, "error ${error.category}/${error.code}")
            return null
        }
    }

    private fun progress() = object : GeckoSession.ProgressDelegate {
        override fun onPageStart(session: GeckoSession, url: String) {
            // A refused link is reported here before it is refused, and a new session first reports a blank
            // page. Neither replaces the page.
            if (!serves(url)) return
            this@GeckoDashboardSurface.url = url
            leaving = questions.port
            events.pageStarted(this@GeckoDashboardSurface, url)
        }

        override fun onPageStop(session: GeckoSession, success: Boolean) {
            // Still there when the load ends: a file or a stopped load replaced nothing.
            leaving = null
            if (url != "about:blank") events.pageFinished(this@GeckoDashboardSurface)
        }
    }

    private fun content() = object : GeckoSession.ContentDelegate {
        /** The new document's first paint: the previous page is no longer drawn. */
        override fun onFirstContentfulPaint(session: GeckoSession) {
            url?.let { events.pageShown(this@GeckoDashboardSurface, it) }
        }

        override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
            runCatching { response.body?.close() }
            events.fileArrived(this@GeckoDashboardSurface)
        }

        override fun onCrash(session: GeckoSession) = gone(crashed = true)

        override fun onKill(session: GeckoSession) = gone(crashed = false)
    }

    private fun gone(crashed: Boolean) {
        events.gone(this, crashed) {
            (geckoView.parent as? android.view.ViewGroup)?.removeView(geckoView)
            destroy()
        }
    }

    private fun historyDelegate() = object : GeckoSession.HistoryDelegate {
        override fun onHistoryStateChange(session: GeckoSession, history: GeckoSession.HistoryDelegate.HistoryList) {
            historyList = SurfaceHistory(history.map { it.uri }, history.currentIndex)
        }
    }

    /**
     * What a system WebView dashboard has without asking: camera and intercom streams start with sound,
     * and the dashboard keeps its storage. GeckoView asks for each, and with no answer refuses it, so the
     * dashboard's own pages get them; any other page and any other permission is refused. Reaching the
     * owner's network is a runtime preference, since GeckoView does not always ask for it.
     */
    private fun permissions() = object : GeckoSession.PermissionDelegate {
        override fun onContentPermissionRequest(
            session: GeckoSession,
            perm: GeckoSession.PermissionDelegate.ContentPermission,
        ): GeckoResult<Int> {
            val dashboard = serves(perm.uri)
            val granted = dashboard && perm.permission in DASHBOARD_PERMISSIONS
            if (!granted) Log.i(TAG, "GeckoView permission ${perm.permission} refused for ${originOf(perm.uri)}")
            return GeckoResult.fromValue(
                if (granted) GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY,
            )
        }

        /**
         * The page's microphone, decided as the system WebView's capture requests are. A request with video is
         * refused here, before the panel's camera is reserved and lit for a picture this surface does not hand over.
         */
        override fun onMediaPermissionRequest(
            session: GeckoSession,
            uri: String,
            video: Array<out MediaSource>?,
            audio: Array<out MediaSource>?,
            callback: GeckoSession.PermissionDelegate.MediaCallback,
        ) {
            if (video != null) {
                callback.reject()
                return
            }
            val microphone = audio?.firstOrNull { it.source == MediaSource.SOURCE_MICROPHONE } ?: audio?.firstOrNull()
            events.captureRequested(this@GeckoDashboardSurface, object : CaptureRequest {
                override val origin = uri
                override val resources = listOfNotNull(
                    audio?.let { PermissionRequest.RESOURCE_AUDIO_CAPTURE },
                ).toTypedArray()
                override fun grant(resources: Array<String>) =
                    if (microphone != null && PermissionRequest.RESOURCE_AUDIO_CAPTURE in resources) {
                        pushMute()
                        callback.grant(null as String?, microphone.id)
                    } else {
                        callback.reject()
                    }
                override fun deny() = callback.reject()
            })
        }

        /** GeckoView asks before capturing; a panel holds the permission or goes without, never a prompt. */
        override fun onAndroidPermissionsRequest(
            session: GeckoSession,
            permissions: Array<out String>?,
            callback: GeckoSession.PermissionDelegate.Callback,
        ) {
            val held = permissions.orEmpty().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
            if (held) callback.grant() else callback.reject()
        }
    }

    private fun prompts() = object : GeckoSession.PromptDelegate {
        override fun onAlertPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.AlertPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            events.alert(this@GeckoDashboardSurface, prompt.message.orEmpty()) { result.complete(prompt.dismiss()) }
            return result
        }

        override fun onButtonPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.ButtonPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            events.confirm(this@GeckoDashboardSurface, prompt.message.orEmpty()) { ok ->
                result.complete(
                    prompt.confirm(
                        if (ok) GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE
                        else GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE,
                    ),
                )
            }
            return result
        }

        /** Never trap a touchless panel behind a "leave this page?" dialog. */
        override fun onBeforeUnloadPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.BeforeUnloadPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> =
            GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
    }

    // Last, so every delegate it hands GeckoView is initialised: an installed extension runs the
    // callback at once.
    init {
        session.navigationDelegate = navigation()
        session.progressDelegate = progress()
        session.contentDelegate = content()
        session.historyDelegate = historyDelegate()
        session.promptDelegate = prompts()
        session.permissionDelegate = permissions()
        session.open(BundledGeckoRuntime.get(context))
        GeckoBridgeExtension.onRestart(id, ::bridgeRestarted)
        geckoView.setSession(session)
        GeckoBridgeExtension.whenReady(context) { installed ->
            if (!destroyed && installed != null) bind(installed)
        }
    }

    private companion object {
        const val TAG = DashboardActivity.TAG

        val DASHBOARD_PERMISSIONS = setOf(
            GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
            GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
            GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE,
        )
    }
}
