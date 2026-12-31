package io.panelassistant.android

import android.os.Handler
import android.util.Log
import androidx.webkit.WebViewFeature
import io.panelassistant.android.assist.PanelBroadcast
import io.panelassistant.android.assist.SoundLink
import io.panelassistant.android.assist.VoiceAttention
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityLearningRuntime
import io.panelassistant.android.dashboard.EntityObserverBootstrap
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.dashboard.EntityObserverHostSource
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime
import io.panelassistant.android.panelassistant.PanelNotification
import java.util.LinkedHashMap

internal class ExternalV2BridgeUnavailable(cause: Throwable) : RuntimeException(cause)

private const val OBSERVER_OBJECT = "__panelAssistantEntityObserver"

private data class PendingV2Auth(
    val config: Config,
    val generation: Long,
    val session: ExternalBusController.Session,
    val payload: String,
    val force: Boolean,
)

private data class V2BridgeDocument(
    val config: Config,
    val generation: Long,
    val session: ExternalBusController.Session,
    val filterLease: EntityFilterTelemetry.Lease?,
    var committed: Boolean = false,
    var loaded: Boolean = false,
    var recoveryShown: Boolean = false,
    var assistAdvertised: Boolean = false,
)

private class ObserverBridgeDocument(
    val bridge: EntityObserverDocumentBridge,
    val v2: V2BridgeDocument,
) {
    var view: DashboardSurface? = null
    var script: SurfaceScript? = null
}

private class ViewListenerRegistration(val view: DashboardSurface, val origins: Set<String>) {
    var v2Attempted = false
    var observerAttempted = false
    var observerInstalled = false
}

/** Android registration boundary, shared by initial creation and prospective navigation. */
internal open class ObserverWebView {
    open fun supported(view: DashboardSurface, feature: String) = view.supports(feature)
    open fun source(view: DashboardSurface, asset: String): String =
        view.view.resources.assets.open(asset).bufferedReader().use { it.readText() }
    open fun script(view: DashboardSurface, source: String, origins: Set<String>): SurfaceScript =
        view.addDocumentStartScript(source, origins)
    open fun listener(view: DashboardSurface, origins: Set<String>, listener: SurfaceMessageListener) =
        view.addMessageListener(OBSERVER_OBJECT, origins, listener)
    open fun removeListener(view: DashboardSurface) =
        view.removeMessageListener(OBSERVER_OBJECT)
}

/**
 * The dashboard's half of the Home Assistant frontend bridge: the `externalAppV2` and `haPaneldV2`
 * listeners, the per-document external-bus session, the bounded external-auth queue and the V2
 * handshake gate. [DashboardLoader] decides what a connection event means;
 * this owns the wire. Every callback posts on the activity's own [main] Handler, so the activity's
 * `removeCallbacksAndMessages(null)` at destroy still clears all of them.
 */
internal class DashboardFrontendBridge(
    private val main: Handler,
    private val scope: CoroutineScope,
    private val host: Host,
    /** Receives this document's captured native lease; ordinary Activity construction leaves it off. */
    private val observerFactory: ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)? = null,
    private val observerWebView: ObserverWebView = ObserverWebView(),
) {
    interface Host {
        /** The renderer generation is still the activity's live one. */
        fun rendererCurrent(generation: Long): Boolean
        /** The connection route the renderer was built on is still the configured one. */
        fun routeCurrent(): Boolean
        fun currentWeb(): DashboardSurface?
        fun frontendConnected(): Boolean
        /** A native loading screen covers the page, so the frontend may drop its own splash. */
        val hasSplashscreen: Boolean get() = false
        fun onFrontendRecovery() {}
        fun onFrontendLoaded(generation: Long, session: ExternalBusController.Session) {}
        /** Read at document start, never captured: the activity replaces its lease as the filter changes. */
        fun entityFilterLease(): EntityFilterTelemetry.Lease?
        /** Only before an explicit navigation, on the WebView whose filter is already registered. */
        fun prepareObserverDocument(view: DashboardSurface, lease: EntityFilterTelemetry.Lease?): Boolean = false
        fun onConnectionStatus(event: ExternalBusProtocol.ConnectionEvent, generation: Long, session: ExternalBusController.Session)
        fun onThemeUpdate(generation: Long, session: ExternalBusController.Session)
        fun onAuthRejected(generation: Long)
        fun onNotificationActions(bounds: Pair<Double, Double>?) {}
        /** Someone is watching a camera or on a call, so the screen stays on. */
        fun onCameraWatched(watched: Boolean) {}
        /** Somebody is talking hands-free, so nobody needs to touch the page for it to stay. */
        fun onConversing() {}
        /** The screen is lit, as the renderer last saw it. */
        fun screenAwake(): Boolean = true
        fun openConfigScreen()
        /** Whether this panel has voice settings to open. */
        fun hasVoiceSettings(): Boolean = false
        fun openVoiceSettings() {}
        /** Whether the page being answered was built to hand its Assist button to the panel. */
        fun nativeAssist(): Boolean = false
        /** The dashboard's Assist button was pressed on a page that hands it to the panel. */
        fun showAssist(request: ExternalBusProtocol.Incoming.AssistShow) {}
        /** The panel's own microphone for a broadcast spoken here; null while the service offers none. */
        fun broadcast(): PanelBroadcast? = null
        /** The panel's conversations with a camera; null while the service offers none. */
        fun soundLink(): SoundLink? = null
        /** The bridge itself chose a navigation to [path] (a notification card's link). */
        fun onNavigateChosen(path: String) {}
    }

    // One bounded owner for typed app→frontend commands and their per-document result correlation.
    private val externalBus = ExternalBusController()
    var session: ExternalBusController.Session? = null
        private set
    private var notificationAttachment: PanelNotificationRuntime.Attachment? = null
    val notificationAdmission = PanelNotificationAdmission()
    private var notificationSetting: AutoCloseable? = null
    private var v2BridgeDocument: V2BridgeDocument? = null
        set(document) {
            notificationSetting?.close()
            setWatched(WatchedCamera.DIALOG, false)
            field = document
            // Observe the document even while HA is disconnected: held cards survive a new snapshot.
            notificationSetting = document?.config?.observeNotificationsOff {
                scope.launch {
                    if (current(document.generation, document.session)) clearNotificationCards()
                }
            }
        }
    private var v2ListenerView: DashboardSurface? = null
    private var viewListeners: ViewListenerRegistration? = null
    private var observerDocument: ObserverBridgeDocument? = null
    private var legacyLearningScript: SurfaceScript? = null
    private var expectedPageStartUrl: String? = null
    private val busTimeouts = LinkedHashMap<Int, Runnable>()
    private val v2Handshake = V2HandshakeGate(V2_MISSING_RELOAD_LIMIT)
    // V2 callbacks arrive on the UI thread. Keep at most one blocking auth resolution in flight and
    // one latest request waiting behind it; repeated frontend requests cannot grow coroutine retention.
    private val authQueue = BoundedAuthQueue<PendingV2Auth>(
        sameOwner = { left, right -> left.session == right.session },
        forced = PendingV2Auth::force,
    )

    fun current(generation: Long, session: ExternalBusController.Session): Boolean =
        host.rendererCurrent(generation) && externalBus.owns(session) && host.routeCurrent()

    /** A mounted document can acquire source custody only by starting a genuine new navigation. */
    fun requiresEntityFilterGrantReload(): Boolean {
        val document = v2BridgeDocument ?: return false
        if (!document.config.dashboardEntityLearningEnabled || !current(document.generation, document.session)) return false
        val currentGrant = PanelAssistantFilterObserverRuntime.currentGrantLife()
        return observerDocument?.bridge?.grantLife != currentGrant &&
            (currentGrant != null || !document.config.dashboardEntityServerManaged)
    }

    /** Rotate the bounded per-document controller before navigation. The listeners themselves stay
     * attached across ordinary HA reloads/redirects, as in upstream Android; their callback resolves
     * this current context rather than retaining a replaced document's credentials or session. */
    fun beginDocument(
        view: DashboardSurface,
        config: Config,
        generation: Long,
    ): ExternalBusController.Session {
        // A late navigation callback cannot certify that document's earlier config load.
        retireObserver()
        retirePage()
        clearBusTimeouts()
        authQueue.clear()
        val session = externalBus.beginDocument(generation, config.dashboardNativeKiosk)
        this.session = session
        v2Handshake.begin(session)
        v2BridgeDocument = V2BridgeDocument(config, generation, session, host.entityFilterLease())
        try {
            if (v2ListenerView !== view) installListeners(view, config)
            else listenersFor(view, config)
        } catch (error: Throwable) {
            externalBus.invalidate()
            this.session = null
            v2BridgeDocument = null
            throw ExternalV2BridgeUnavailable(error)
        }
        return session
    }

    /** The caller has not started navigation. A late page-start must use [beginDocument] instead. */
    fun openDocumentForNavigation(view: DashboardSurface, config: Config, generation: Long) {
        beginDocument(view, config, generation)
        val document = v2BridgeDocument ?: return
        try {
            if (host.prepareObserverDocument(view, document.filterLease) && v2BridgeDocument === document) {
                captureObserver(document)
            }
        } catch (_: Exception) {
            // Optional capture cannot prevent the caller's navigation.
        }
        if (v2BridgeDocument === document) installLearningScripts(view, config)
    }

    /** The document a WebView about to be created will load: opened before the listeners are installed. */
    fun openDocumentForCreate(config: Config, generation: Long) {
        retireObserver()
        retireLegacyLearning()
        retirePage()
        val session = externalBus.beginDocument(generation, config.dashboardNativeKiosk)
        this.session = session
        v2Handshake.begin(session)
        authQueue.clear()
        val document = V2BridgeDocument(config, generation, session, host.entityFilterLease())
        v2BridgeDocument = document
        captureObserver(document)
    }

    private fun captureObserver(document: V2BridgeDocument) {
        try {
            observerFactory?.invoke(document.filterLease)?.let { observer ->
                if (v2BridgeDocument === document) observerDocument = ObserverBridgeDocument(observer, document)
                else runCatching { observer.close() }
            }
        } catch (_: Exception) {
            // Optional observation never prevents constructing the dashboard.
        }
    }

    /** WebView creation failed after [openDocumentForCreate]. */
    fun abandonCreate() {
        retireObserver()
        retireLegacyLearning()
        retirePage()
        externalBus.invalidate()
        session = null
        v2BridgeDocument = null
        v2ListenerView = null
        viewListeners = null
    }

    fun expectPageStart(url: String) {
        expectedPageStartUrl = url
    }

    /** The URL the app itself last loaded, cleared as it is read by the page-start callback. */
    fun consumeExpectedPageStart(): String? = expectedPageStartUrl.also { expectedPageStartUrl = null }

    /** Local recovery documents never need credentials or the external bus. */
    fun suspend(view: DashboardSurface) {
        retireObserver()
        retirePage()
        clearBusTimeouts()
        authQueue.clear()
        externalBus.invalidate()
        session = null
        v2BridgeDocument = null
    }

    /** The renderer is being torn down; [retireView] follows for the view being destroyed. */
    fun teardown() {
        retireObserver()
        retireLegacyLearning()
        retirePage()
        externalBus.invalidate()
        session = null
        v2BridgeDocument = null
        authQueue.clear()
        v2Handshake.reset()
        expectedPageStartUrl = null
        clearBusTimeouts()
    }

    /** The renderer process died under the current WebView. */
    fun invalidateForCrash() {
        retireObserver()
        retireLegacyLearning()
        retirePage()
        externalBus.invalidate()
        session = null
        v2BridgeDocument = null
        v2ListenerView = null
        viewListeners = null
        authQueue.clear()
        v2Handshake.reset()
        clearBusTimeouts()
    }

    fun resetHandshake() = v2Handshake.reset()

    /** The handshake watchdog fired: true when the missing V2 envelope has used up its reload budget. */
    fun handshakeTimedOut(): Boolean {
        val session = session
        return session != null && v2Handshake.onTimeout(session)
    }

    fun commitDocument(generation: Long) {
        val document = v2BridgeDocument ?: return
        if (!current(generation, document.session) || document.committed) return
        v2Handshake.commit(document.session)
        document.committed = true
        host.currentWeb()?.evaluate(
            DashboardLaunchHandoff.commit(document.session.documentEpoch, host.hasSplashscreen), null,
        )
    }

    fun finishDocument(generation: Long) {
        session?.takeIf { current(generation, it) }?.let(v2Handshake::finish)
    }

    fun navigate(path: String, replace: Boolean = true) {
        val session = session ?: return
        dispatch(externalBus.navigate(session, path, replace))
    }

    /** Have a page that believes it is connected open a fresh connection to Home Assistant, without a reload. */
    fun reconnect() {
        session?.let { session -> dispatch(externalBus.restart(session)) }
    }

    fun updateKioskPreference(kiosk: Boolean) {
        session?.let { session -> dispatch(externalBus.updateKioskPreference(session, kiosk)) }
    }

    fun connected(session: ExternalBusController.Session) = dispatch(externalBus.onConnection(session, true))

    fun disconnected(session: ExternalBusController.Session) {
        externalBus.onConnection(session, false)
    }

    /** Revoke exact-view custody; WebView.destroy releases its inert provider registrations. */
    fun retireView(view: DashboardSurface) {
        observerDocument?.takeIf { it.view === view }?.let(::retireObserver)
        if (v2ListenerView === view) v2ListenerView = null
        if (viewListeners?.view === view) viewListeners = null
    }

    private fun listenersFor(view: DashboardSurface, config: Config): ViewListenerRegistration {
        val origins = dashboardDocumentStartOrigins(config.haEffectiveUrl, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))
        return viewListeners?.takeIf { it.view === view }?.also {
            check(it.origins == origins) { "Listener origins require a new WebView" }
        } ?: ViewListenerRegistration(view, origins.toSet()).also { viewListeners = it }
    }

    fun installListeners(
        view: DashboardSurface,
        config: Config,
    ) {
        val registration = listenersFor(view, config)
        if (v2ListenerView === view) return
        check(!registration.v2Attempted) { "V2 listener registration already attempted" }
        registration.v2Attempted = true
        check(view.supports(WebViewFeature.WEB_MESSAGE_LISTENER))
        val allowedOrigins = registration.origins
        view.removeJavascriptInterface("externalApp")
        // Installation happens only before an HA navigation, never during an ordinary reload. Remove
        // defensively so a provider-restored name cannot make add fail or retain an unknown callback.
        runCatching { view.removeMessageListener(EXTERNAL_APP_V2) }
        runCatching { view.removeMessageListener(HaPaneldV2Protocol.OBJECT_NAME) }
        view.addMessageListener(EXTERNAL_APP_V2, allowedOrigins) {
                callbackView, message, sourceOrigin, isMainFrame, reply ->
            onExternalMessage(callbackView, message, sourceOrigin.toString(), isMainFrame) {
                reply.postMessage(it)
            }
        }
        try {
            view.addMessageListener(HaPaneldV2Protocol.OBJECT_NAME, allowedOrigins) {
                    callbackView, message, sourceOrigin, isMainFrame, reply ->
                onPanelMessage(callbackView, message, sourceOrigin.toString(), isMainFrame) { reply.postMessage(it) }
            }
            v2ListenerView = view
        } catch (error: Throwable) {
            runCatching { view.removeMessageListener(EXTERNAL_APP_V2) }
            runCatching { view.removeMessageListener(HaPaneldV2Protocol.OBJECT_NAME) }
            throw error
        }
    }

    /** One selected initial document replaces the legacy learner; it never installs both. */
    fun legacyEntityLearningScript(config: Config, origins: Collection<String>, featureCostsEnabled: Boolean): String? {
        if (!config.dashboardEntityLearningEnabled || observerDocument?.let { it.v2 === v2BridgeDocument } == true) return null
        if (config.localEntityFilterWritesBlocked) return null
        return EntityLearningProtocol.documentStartScript(config.haEffectiveUrl, origins, featureCostsEnabled)
    }

    /** Initial legacy registration retains its position before the outermost theme wrapper. */
    fun installLegacyLearning(view: DashboardSurface, config: Config) {
        retireLegacyLearning()
        try {
            if (observerWebView.supported(view, WebViewFeature.DOCUMENT_START_SCRIPT)) {
                val origins = dashboardDocumentStartOrigins(config.haEffectiveUrl, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))
                legacyEntityLearningScript(config, origins, BuildConfig.FEATURE_COSTS_ENABLED)?.let { source ->
                    legacyLearningScript = observerWebView.script(view, source, origins)
                }
            }
        } catch (_: Exception) {
            // Optional observation cannot prevent a dashboard navigation.
        }
    }

    /** Keep one learner across reloads while this panel still owns its filter. */
    fun installLearningScripts(view: DashboardSurface, config: Config) {
        if (observerDocument != null || config.dashboardEntityServerManaged) retireLegacyLearning()
        installObserver(view, config) { asset -> observerWebView.source(view, asset) }
        if (observerDocument == null && legacyLearningScript == null && !config.dashboardEntityServerManaged) {
            installLegacyLearning(view, config)
        }
    }

    private fun retireLegacyLearning() {
        val script = legacyLearningScript
        legacyLearningScript = null
        runCatching { script?.remove() }
    }

    /** Install the inert receiver before the first load, even without an initial native capture. */
    private fun installObserverListener(view: DashboardSurface, config: Config): ViewListenerRegistration? {
        if (observerFactory == null) return null
        val registration = listenersFor(view, config)
        if (!registration.observerAttempted) {
            registration.observerAttempted = true
            check(v2ListenerView === view)
            check(observerWebView.supported(view, WebViewFeature.WEB_MESSAGE_LISTENER) &&
                observerWebView.supported(view, WebViewFeature.DOCUMENT_START_SCRIPT))
            observerWebView.listener(view, registration.origins) {
                    callbackView, message, sourceOrigin, isMainFrame, reply ->
                val document = observerDocument ?: return@listener
                try {
                    val origin = sourceOrigin.toString()
                    if (viewListeners !== registration || callbackView !== registration.view ||
                        !observerCallbackCurrent(document, callbackView, origin, isMainFrame)) return@listener
                    val raw = message ?: return@listener
                    if (raw.length > EntityObserverDocumentBridge.MAX_RPC_CHARS) return@listener
                    // Both the request and reply retain this exact document and reply channel.
                    scope.launch {
                        try {
                            val response = withContext(Dispatchers.Default) { document.bridge.receive(raw) }
                            withContext(Dispatchers.Main.immediate) {
                                if (response != null && observerCallbackCurrent(document, callbackView, origin, isMainFrame)) {
                                    reply.postMessage(response)
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            main.post { retireObserver(document) }
                            throw cancelled
                        } catch (_: Exception) {
                            main.post { retireObserver(document) }
                        }
                    }
                } catch (_: Exception) {
                    // Unbound or unreadable input cannot retire the selected native document.
                }
            }
            registration.observerInstalled = true
        }
        return registration.takeIf { it.observerInstalled }
    }

    /** Document scripts rotate independently of the physical WebView's stable receiver. */
    fun installObserver(view: DashboardSurface, config: Config, source: (String) -> String) {
        val document = observerDocument
        try {
            val registration = installObserverListener(view, config)
            if (document == null) return
            if (document.view != null) return
            check(registration != null)
            check(document.v2 === v2BridgeDocument && v2ListenerView === view)
            val origins = registration.origins
            val nativeSource = source("entity-observer-native.mjs")
            val bootstrap = if (config.dashboardEntityLearningEnabled) EntityObserverHostSource.script(
                document.bridge.document,
                config.haEffectiveUrl,
                origins,
                nativeSource,
                source("entity-observer-load.mjs"),
                source("entity-observer-codec.mjs"),
                BuildConfig.FEATURE_COSTS_ENABLED,
                mountedAutoEntities = BuildConfig.ENTITY_FILTER_PROTOTYPE,
            ) else EntityObserverBootstrap.script(document.bridge.document, nativeSource)
            document.view = view
            val script = observerWebView.script(view, bootstrap, origins)
            if (observerDocument === document && document.v2 === v2BridgeDocument) document.script = script
            else {
                runCatching { script.remove() }
                retireObserver(document)
            }
        } catch (_: Exception) {
            retireObserver(document)
        }
    }

    private fun observerCallbackCurrent(
        document: ObserverBridgeDocument,
        callbackView: DashboardSurface,
        sourceOrigin: String?,
        isMainFrame: Boolean,
    ): Boolean = observerDocument === document && document.view === callbackView &&
        v2CallbackCurrent(callbackView, document.v2, sourceOrigin, isMainFrame)

    private fun retireObserver(document: ObserverBridgeDocument? = observerDocument) {
        if (document == null) return
        if (observerDocument === document) observerDocument = null
        runCatching { document.script?.remove() }
        document.script = null
        runCatching { document.bridge.close() }
        document.view = null
    }

    internal fun onExternalMessage(
        callbackView: DashboardSurface,
        raw: String?,
        sourceOrigin: String?,
        isMainFrame: Boolean,
        reply: (String) -> Unit,
    ) {
        val document = v2BridgeDocument ?: return
        if (!v2CallbackCurrent(callbackView, document, sourceOrigin, isMainFrame)) return
        when (val incoming = ExternalAppV2Protocol.parse(raw)) {
            is ExternalAppV2Protocol.Incoming.GetExternalAuth -> {
                if (enqueueV2Auth(document, incoming.payload)) markV2Observed(document.session)
            }
            is ExternalAppV2Protocol.Incoming.RevokeExternalAuth -> {
                val reply = ExternalAuthProtocol.revokeReply(incoming.payload)
                if (reply != null) markV2Observed(document.session)
                evaluateBridgeReply(reply, document.generation, document.session)
            }
            is ExternalAppV2Protocol.Incoming.ExternalBus -> {
                val bus = ExternalBusProtocol.parse(incoming.payload)
                if (bus == ExternalBusProtocol.Incoming.FrontendLoaded) {
                    // Only the sending JS object gets this reply, even across a same-origin reload.
                    reply(DashboardLaunchHandoff.LOADED)
                    return
                }
                if (bus !is ExternalBusProtocol.Incoming.Malformed) markV2Observed(document.session)
                handleExternalBus(bus, document.generation, document.session)
            }
            is ExternalAppV2Protocol.Incoming.Malformed ->
                Log.w(TAG, "ignored malformed externalAppV2 envelope (${incoming.reason})")
            is ExternalAppV2Protocol.Incoming.Unknown -> Unit
        }
    }

    internal fun onPanelMessage(
        callbackView: DashboardSurface,
        raw: String?,
        sourceOrigin: String?,
        isMainFrame: Boolean,
        reply: (String) -> Unit = {},
    ) {
        val document = v2BridgeDocument ?: return
        if (!v2CallbackCurrent(callbackView, document, sourceOrigin, isMainFrame)) return
        val incoming = HaPaneldV2Protocol.parse(raw)
        // Posted, so what the page hears keeps the order it was said in from any thread, and only while it is still this page.
        val page = { text: String ->
            main.post { if (v2CallbackCurrent(callbackView, document, sourceOrigin, isMainFrame)) runCatching { reply(text) } }
            Unit
        }
        val link = host.soundLink()
        when (incoming) {
            is HaPaneldV2Protocol.Incoming.Broadcast -> return handleBroadcast(incoming, page)
            HaPaneldV2Protocol.Incoming.TalkQuery -> return page(SoundLink.state(link?.offered() == true))
            is HaPaneldV2Protocol.Incoming.TalkStart -> converse(
                connected = { page(SoundLink.CONNECTED) }, ended = { page(SoundLink.ended(it)) },
            ) { start(incoming.camera, hear = true, it) }
            HaPaneldV2Protocol.Incoming.TalkStop -> link?.close(SoundLink.End.HUNG_UP)
            HaPaneldV2Protocol.Incoming.CallStart -> converse(
                connected = { page(SoundLink.CALL_CONNECTED) }, ended = { page(SoundLink.callEnded(it)) },
            ) { if (dial(it)) page(SoundLink.CALL_READY) }
            is HaPaneldV2Protocol.Incoming.CallTalk -> link?.reach(incoming.camera)
            HaPaneldV2Protocol.Incoming.CallRing -> {
                PanelNotificationRuntime.watched() // the screen stays lit while it rings
                PanelNotificationRuntime.ring()
                VoiceAttention.ring(main)
            }
            HaPaneldV2Protocol.Incoming.CallRingEnd -> VoiceAttention.stopRinging()
            HaPaneldV2Protocol.Incoming.CallAnswer -> converse(
                connected = { page(SoundLink.CONNECTED) }, ended = { page(SoundLink.ended(it)) },
            ) { answer(it) }
            else -> Unit
        }
        handleHaPaneldV2(incoming, document.config, document.generation, document.session, document.filterLease)
    }

    private fun handleBroadcast(incoming: HaPaneldV2Protocol.Incoming.Broadcast, page: (String) -> Unit) {
        val broadcast = host.broadcast()
        when (incoming) {
            HaPaneldV2Protocol.Incoming.Broadcast.QUERY -> page(PanelBroadcast.state(broadcast?.room(), calls = host.soundLink()?.offered() == true))
            HaPaneldV2Protocol.Incoming.Broadcast.TALK -> broadcast?.talk(page) ?: page(PanelBroadcast.refused(PanelBroadcast.UNAVAILABLE))
            HaPaneldV2Protocol.Incoming.Broadcast.STOP -> broadcast?.close(PanelBroadcast.Cause.LET_GO)
        }
    }

    /** What the page asked for and has not ended, for which the screen stays lit; one more while a new one replaces the last. */
    private val conversations = mutableSetOf<SoundLink.Listener>()

    private fun <T> converse(connected: (String) -> Unit, ended: (SoundLink.End) -> Unit, begin: SoundLink.(SoundLink.Listener) -> T): T? {
        val link = host.soundLink() ?: return null.also { ended(SoundLink.End.UNAVAILABLE) }
        val asked = object : SoundLink.Listener {
            override fun connected(id: String) { main.post { connected(id) } }
            override fun ended(id: String, end: SoundLink.End) {
                main.post {
                    conversations -= this
                    setWatched(WatchedCamera.CONVERSATION, conversations.isNotEmpty())
                    ended(end)
                }
            }
        }
        conversations += asked
        setWatched(WatchedCamera.CONVERSATION, true)
        return link.begin(asked)
    }

    /** The camera dialog's, which Home Assistant can name, to stop it, only once it has connected. */
    private var dialogConversation: String? = null

    /** The camera dialog plays the camera's sound itself, so its conversation only sends. */
    private fun startStream(request: ExternalBusProtocol.Incoming.StreamStart, generation: Long, session: ExternalBusController.Session) {
        fun answer(script: String) {
            if (current(generation, session)) host.currentWeb()?.evaluate(script, null)
        }
        if (request.streamType != "microphone") return answer(ExternalBusProtocol.streamRefused(request.id, "unsupported_stream_type"))
        val camera = request.camera ?: return answer(ExternalBusProtocol.streamRefused(request.id, SoundLink.End.UNAVAILABLE.code))
        var stream: String? = null
        dialogConversation = converse(connected = {
            stream = it
            answer(ExternalBusProtocol.streamStarted(request.id, it))
        }, ended = { end ->
            val started = stream
            if (started == null) answer(ExternalBusProtocol.streamRefused(request.id, end.code))
            else if (end != SoundLink.End.HUNG_UP) dispatch(externalBus.streamStopped(session, started, end.code))
        }) { start(camera, hear = false, it) }
    }

    private fun markV2Observed(session: ExternalBusController.Session) {
        if (!externalBus.owns(session)) return
        v2Handshake.observe(session)
    }

    private fun v2CallbackCurrent(
        callbackView: DashboardSurface,
        document: V2BridgeDocument,
        sourceOrigin: String?,
        isMainFrame: Boolean,
    ): Boolean = v2BridgeDocument === document && isMainFrame &&
        current(document.generation, document.session) && host.currentWeb() === callbackView &&
        sameDashboardOrigin(sourceOrigin, callbackView.getUrl())

    private fun enqueueV2Auth(
        document: V2BridgeDocument,
        payload: String,
    ): Boolean {
        if (v2BridgeDocument !== document || !current(document.generation, document.session)) return false
        val force = ExternalAuthProtocol.validAuthRequestForce(payload) ?: return false
        val request = PendingV2Auth(document.config, document.generation, document.session, payload, force)
        authQueue.offer(request)?.let(::resolveV2Auth)
        return true
    }

    private fun resolveV2Auth(work: BoundedAuthQueue.Work<PendingV2Auth>) {
        val request = work.request
        scope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) {
                        HaCredentialManager.resolve(
                            request.config,
                            force = request.force,
                            stillCurrent = { current(request.generation, request.session) },
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "external auth resolution failed transiently: ${error.javaClass.simpleName}")
                    DashboardAuth.Result(null)
                }
                if (result.rejected && current(request.generation, request.session)) {
                    host.onAuthRejected(request.generation)
                }
                evaluateBridgeReply(
                    ExternalAuthProtocol.authReply(
                        request.payload,
                        result.session?.accessToken,
                        result.session?.expiresInSec ?: 0L,
                    ),
                    request.generation,
                    request.session,
                )
            } finally {
                authQueue.complete(work) { next ->
                    current(next.generation, next.session)
                }?.let(::resolveV2Auth)
            }
        }
    }

    private fun evaluateBridgeReply(
        script: String?,
        generation: Long,
        session: ExternalBusController.Session,
    ) {
        if (script != null && current(generation, session)) host.currentWeb()?.evaluate(script, null)
    }

    private fun handleHaPaneldV2(
        incoming: HaPaneldV2Protocol.Incoming,
        config: Config,
        generation: Long,
        session: ExternalBusController.Session,
        filterLease: EntityFilterTelemetry.Lease?,
    ) {
        if (!current(generation, session)) return
        when (incoming) {
            is HaPaneldV2Protocol.Incoming.NotificationRendererReady -> {
                retireNotifications()
                if (incoming.ready) {
                    // A newly mounted page may have restored cards while this document was loading.
                    if (!config.notificationsEnabled) clearNotificationCards()
                    val credential = config.haAuthSnapshot().stableOwner()
                    notificationAttachment = PanelNotificationRuntime.attach(credential) { notification, admit ->
                        deliverNotification(notification, config, generation, session, admit)
                    }
                    tellScreen()
                }
            }
            is HaPaneldV2Protocol.Incoming.NotificationActions -> {
                if (notificationAttachment != null) host.onNotificationActions(incoming.bounds)
            }
            is HaPaneldV2Protocol.Incoming.NotificationCallback -> {
                // Only the document that owns the renderer, signed in as the session's account, is heard.
                val forwarded = PanelNotificationRuntime.callback(notificationAttachment, incoming.callback)
                // The card opens a same-HA path through the frontend's own navigation, as any link would.
                if (forwarded) incoming.uri?.let {
                    host.onNavigateChosen(it)
                    navigate(it, replace = false)
                }
            }
            is HaPaneldV2Protocol.Incoming.NotificationLive ->
                if (notificationAttachment != null) setWatched(WatchedCamera.CARD, incoming.live)
            is HaPaneldV2Protocol.Incoming.VideoStreams ->
                io.panelassistant.android.dashboard.VideoCost.report(incoming.streams)
            is HaPaneldV2Protocol.Incoming.NotificationUnseen ->
                Log.w(TAG, "notification not shown: it left before it reached the screen (timeout behind a more prominent card, or too many held)")
            is HaPaneldV2Protocol.Incoming.CardCosts ->
                io.panelassistant.android.dashboard.CardCosts.answered(incoming.answer)
            is HaPaneldV2Protocol.Incoming.Launch -> {
                val document = v2BridgeDocument ?: return
                if (!document.committed || document.loaded || incoming.epoch != session.documentEpoch) return
                if (incoming.loaded) {
                    document.loaded = true
                    markV2Observed(session)
                    handleExternalBus(ExternalBusProtocol.Incoming.FrontendLoaded, generation, session)
                } else if (!document.recoveryShown) {
                    document.recoveryShown = true
                    host.onFrontendRecovery()
                }
            }
            HaPaneldV2Protocol.Incoming.EntityFilterSubscriptionModified -> {
                val lease = filterLease ?: return
                if (config.dashboardEntityFilterEnabled) EntityFilterTelemetry.subscriptionModified(lease)
            }
            is HaPaneldV2Protocol.Incoming.EntityFilterTrafficMetrics -> {
                val lease = filterLease ?: return
                if (incoming.payload.length > 512) return
                runCatching { EntityFilterProtocol.parseTrafficBatch(incoming.payload) }
                    .onSuccess { EntityFilterTelemetry.traffic(lease, it) }
            }
            is HaPaneldV2Protocol.Incoming.EntityLearningAccesses -> {
                if (!config.dashboardEntityLearningEnabled) return
                if (incoming.payload.length < EntityLearningProtocol.MAX_NATIVE_BRIDGE_PAYLOAD_CHARS) {
                    EntityLearningRuntime.recordAccessBatch(incoming.payload)
                } else FeatureCosts.registry.recordDropped(FeatureCostOperation.ENTITY_BROWSER_OBSERVER)
            }
            is HaPaneldV2Protocol.Incoming.EntityLearningMetrics -> {
                if (!config.dashboardEntityLearningEnabled) return
                if (incoming.payload.length < EntityLearningProtocol.MAX_NATIVE_BRIDGE_PAYLOAD_CHARS) {
                    EntityLearningRuntime.recordMetricBatch(incoming.payload)
                } else FeatureCosts.registry.recordDropped(FeatureCostOperation.ENTITY_BROWSER_OBSERVER)
            }
            is HaPaneldV2Protocol.Incoming.Malformed ->
                Log.w(TAG, "ignored malformed haPaneldV2 envelope (${incoming.reason})")
            is HaPaneldV2Protocol.Incoming.Unknown -> Unit
            is HaPaneldV2Protocol.Incoming.Broadcast, HaPaneldV2Protocol.Incoming.TalkQuery,
            is HaPaneldV2Protocol.Incoming.TalkStart, HaPaneldV2Protocol.Incoming.TalkStop,
            HaPaneldV2Protocol.Incoming.CallStart, is HaPaneldV2Protocol.Incoming.CallTalk,
            HaPaneldV2Protocol.Incoming.CallRing, HaPaneldV2Protocol.Incoming.CallRingEnd, HaPaneldV2Protocol.Incoming.CallAnswer -> Unit // answered in [onPanelMessage], which holds the reply
        }
    }

    private fun clearNotificationCards() {
        notificationAdmission.revokeAll()
        host.currentWeb()?.evaluate("window.__panelNotifications && window.__panelNotifications.clear()", null)
    }

    /** A page loaded in the dark runs visible until it settles, so a card's camera waits to be told the screen is lit. */
    fun tellScreen() {
        if (notificationAttachment == null) return
        host.currentWeb()?.evaluate("window.__panelNotifications && window.__panelNotifications.screen(${host.screenAwake()})", null)
    }

    /** A camera on a card, in a dialog, in a conversation or in use by the page itself. */
    private enum class WatchedCamera(val limitMs: Long?) {
        CARD(CAMERA_WATCH_LIMIT_MS), DIALOG(CAMERA_WATCH_LIMIT_MS), CONVERSATION(SoundLink.CALL_LIMIT_MS + CAMERA_WATCH_LIMIT_MS),
        PAGE(null)
    }
    private val watched = mutableSetOf<WatchedCamera>()
    private val endWatched = WatchedCamera.entries.associateWith { Runnable { setWatched(it, false) } }
    /** Renewed rather than held, so nothing has to be undone when the camera goes: the last delay just runs out. */
    private val renewScreenDelay = object : Runnable {
        override fun run() {
            PanelNotificationRuntime.watched()
            if (WatchedCamera.CONVERSATION in watched) host.onConversing()
            main.postDelayed(this, SCREEN_DELAY_RENEWAL_MS)
        }
    }

    /** Android reports when the page stops capturing, so a call needs no card timeout. */
    fun watchPageCamera(on: Boolean) = setWatched(WatchedCamera.PAGE, on)

    /** The card ends its own live time and a dialog may stay open for good, so each is held for the limit at most. */
    private fun setWatched(camera: WatchedCamera, on: Boolean) {
        camera.limitMs?.let { limit ->
            val end = endWatched.getValue(camera)
            main.removeCallbacks(end)
            if (on) main.postDelayed(end, limit)
        }
        val before = watched.isNotEmpty()
        if (on) watched += camera else watched -= camera
        val now = watched.isNotEmpty()
        if (now == before) return
        if (now) renewScreenDelay.run() else main.removeCallbacks(renewScreenDelay)
        host.onCameraWatched(now)
    }

    /** The document is going: nothing it asked the panel for outlives it. */
    private fun retirePage() {
        VoiceAttention.stopRinging()
        retireNotifications()
        host.broadcast()?.close(PanelBroadcast.Cause.OVER)
        host.soundLink()?.left()
    }

    private fun retireNotifications() {
        setWatched(WatchedCamera.CARD, false)
        host.onNotificationActions(null)
        notificationAdmission.revokeAll()
        PanelNotificationRuntime.detach(notificationAttachment)
        notificationAttachment = null
    }

    private suspend fun deliverNotification(
        notification: PanelNotification,
        config: Config,
        generation: Long,
        session: ExternalBusController.Session,
        admit: () -> Boolean,
    ): String? = suspendCancellableCoroutine { continuation ->
        main.post {
            if (!continuation.isActive) return@post
            fun available() = current(generation, session) && (config.notificationsEnabled || notification.call != null) && host.frontendConnected()
            if (!admit()) { continuation.resume("expired"); return@post }
            val view = host.currentWeb()
            if (view == null || !available()) { continuation.resume("hardware_unavailable"); return@post }
            // The one-use check runs synchronously at JS execution. Cancellation, document retirement
            // and deadlines can revoke a queued evaluation before it reaches the mounted surface.
            val token = notificationAdmission.issue({ continuation.isActive && admit() && available() }) { accepted ->
                main.post {
                    if (continuation.isActive) continuation.resume(when {
                        !admit() -> "expired"
                        !available() || host.currentWeb() !== view -> "hardware_unavailable"
                        accepted -> null
                        else -> "hardware_unavailable"
                    })
                }
            }
            continuation.invokeOnCancellation { notificationAdmission.revoke(token) }
            val script = notificationAdmission.script(token, notification)
            try {
                view.evaluate(script) { result ->
                    if (result != "true") {
                        notificationAdmission.revoke(token)
                        if (continuation.isActive) continuation.resume(if (!admit()) "expired" else "hardware_unavailable")
                    }
                }
            } catch (_: Exception) {
                notificationAdmission.revoke(token)
                if (continuation.isActive) continuation.resume("failed")
            }
        }
    }

    private fun clearBusTimeouts() {
        busTimeouts.values.forEach(main::removeCallbacks)
        busTimeouts.clear()
    }

    /** The only app→frontend external-bus evaluation site. Commands are produced by the typed
     * controller, correlated to this document, and given a one-shot timeout callback. */
    private fun dispatch(command: ExternalBusController.Outbound?) {
        command ?: return
        if (!externalBus.owns(command.session) || !host.rendererCurrent(command.session.rendererGeneration)) return
        val view = host.currentWeb() ?: return
        command.evictedIds.forEach { id -> busTimeouts.remove(id)?.let(main::removeCallbacks) }
        val timeout = Runnable {
            busTimeouts.remove(command.id)
            handleBusCompletion(command.session, externalBus.onTimeout(command.session, command.id))
        }
        busTimeouts[command.id] = timeout
        view.evaluate(command.script, null)
        main.postDelayed(timeout, externalBus.commandTimeoutMs)
    }

    private fun handleBusCompletion(
        session: ExternalBusController.Session,
        completion: ExternalBusController.Completion,
    ) {
        if (!completion.matched || !externalBus.owns(session)) return
        completion.id?.let { id -> busTimeouts.remove(id)?.let(main::removeCallbacks) }
        val kind = when (completion.kind) {
            is ExternalBusController.CommandKind.Navigate -> "navigate"
            is ExternalBusController.CommandKind.KioskMode -> "kiosk_mode/set"
            ExternalBusController.CommandKind.Restart -> "restart"
            is ExternalBusController.CommandKind.StreamStopped -> "webrtc/stream/stopped"
            null -> "unknown"
        }
        val error = completion.error?.let { " error=${it.code.orEmpty()}:${it.message.orEmpty()}" }.orEmpty()
        Log.d(TAG, "bus result command=$kind success=${completion.success}$error")
        dispatch(completion.followUp)
        if (completion.retryKiosk) {
            main.postDelayed(
                { if (externalBus.owns(session)) dispatch(externalBus.retryKiosk(session)) },
                externalBus.kioskRetryDelayMs,
            )
        }
    }

    private fun handleExternalBus(
        incoming: ExternalBusProtocol.Incoming,
        generation: Long,
        session: ExternalBusController.Session,
    ) {
        if (!current(generation, session)) return
        when (incoming) {
            is ExternalBusProtocol.Incoming.ConfigGet -> {
                val view = host.currentWeb() ?: return
                val hasAssist = host.nativeAssist()
                v2BridgeDocument?.assistAdvertised = hasAssist
                view.evaluate(
                    ExternalBusProtocol.configResult(
                        incoming.id,
                        appVersion(),
                        hasAssist = hasAssist,
                        hasSplashscreen = host.hasSplashscreen,
                        hasAssistSettings = host.hasVoiceSettings(),
                        hasCameraMicrophone = host.soundLink()?.offered() == true,
                    ),
                    null,
                )
            }
            ExternalBusProtocol.Incoming.ConfigScreenShow -> runCatching { host.openConfigScreen() }
            ExternalBusProtocol.Incoming.AssistSettings -> runCatching { host.openVoiceSettings() }
            is ExternalBusProtocol.Incoming.ConnectionStatus ->
                host.onConnectionStatus(incoming.event, generation, session)
            ExternalBusProtocol.Incoming.FrontendLoaded -> {
                dispatch(externalBus.onFrontendLoaded(session))
                host.onFrontendLoaded(generation, session)
            }
            ExternalBusProtocol.Incoming.ThemeUpdate -> host.onThemeUpdate(generation, session)
            is ExternalBusProtocol.Incoming.MoreInfo -> {
                setWatched(WatchedCamera.DIALOG, incoming.entityId?.startsWith("camera.") == true)
                // The dialog has closed or moved on, so whatever it had asked for is over.
                dialogConversation?.let { host.soundLink()?.close(SoundLink.End.HUNG_UP, it) }
            }
            // Only a page told the panel takes the button may hand it a press.
            is ExternalBusProtocol.Incoming.AssistShow ->
                if (v2BridgeDocument?.assistAdvertised == true && host.nativeAssist()) host.showAssist(incoming)
            is ExternalBusProtocol.Incoming.StreamStart -> startStream(incoming, generation, session)
            is ExternalBusProtocol.Incoming.StreamStop ->
                incoming.sessionId?.let { host.soundLink()?.close(SoundLink.End.HUNG_UP, it) }
            is ExternalBusProtocol.Incoming.Result ->
                handleBusCompletion(session, externalBus.onResult(session, incoming))
            is ExternalBusProtocol.Incoming.Malformed ->
                Log.w(TAG, "ignored malformed external-bus message (${incoming.reason})")
            is ExternalBusProtocol.Incoming.Unknown -> Unit
        }
    }

    private companion object {
        const val TAG = DashboardActivity.TAG
        const val V2_MISSING_RELOAD_LIMIT = 2           // live-compatible HA but no V2 envelope after one retry
        const val EXTERNAL_APP_V2 = "externalAppV2"
        const val CAMERA_WATCH_LIMIT_MS = 130_000L // past the card's own two minutes (LIVE_MS in notifications.js)
        const val SCREEN_DELAY_RENEWAL_MS = 2_000L      // under the shortest sleep delay, 5 s (auto_sleep_touch_delay_seconds)
    }
}
