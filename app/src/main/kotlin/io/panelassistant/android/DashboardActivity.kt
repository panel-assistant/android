package io.panelassistant.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import io.panelassistant.android.control.PanelTouchObserver
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.panelassistant.android.audio.MicrophoneAdmission
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import io.panelassistant.android.config.RendererApply
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.AndroidSystemEnv
import io.panelassistant.android.dashboard.InjectionScript
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityLearningRuntime
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.RendererEntityHold
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.gesture.PanelGestureDispatcher
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.dashboard.HomeDashboardLaunchCache
import io.panelassistant.android.logship.DashboardConsoleLog
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverFactory
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterPrototype
import io.panelassistant.android.util.DashboardTheme
import io.panelassistant.android.util.HaTransportEvidence
import io.panelassistant.android.util.localIpv4
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Built-in dashboard renderer: a full-screen WebView onto the configured Home
 * Assistant URL, signed in through the frontend's documented external-auth bridge — the same
 * `?external_auth=1` + `window.externalAppV2` contract the HA Companion app uses. Requires `ha_url`
 * and `ha_token` (a long-lived access token set at provisioning); with either blank this activity
 * shows nothing useful, so entry points should gate on [Config.haUrl].
 *
 * Deliberately NOT a Companion replacement: no Android push notifications, no sensors, no media/file-chooser
 * support — users who need those run the Companion app instead. The renderer's whole job is to
 * paint the dashboard and stay alive: a killed renderer process is rebuilt in place rather than
 * crashing the app (the page-level half of the never-blank guarantee).
 */
class DashboardActivity private constructor(
    private val observerAppliedAuthority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?,
    private val captureObserverNativeFactory: (() -> PanelAssistantFilterObserverFactory?)?,
    private val captureObserverDependencies: (() -> PanelAssistantFilterObserverRuntime.CapturedDependencies?)?,
) : AppCompatActivity() {
    /** The internal prototype build can select the same prospective service publication. */
    constructor() : this(null, null, PanelAssistantEntityFilterPrototype.captureDependencies())

    internal constructor(
        observerAppliedAuthority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?,
        captureObserverNativeFactory: (() -> PanelAssistantFilterObserverFactory?)?,
    ) : this(observerAppliedAuthority, captureObserverNativeFactory, null)

    internal constructor(
        captureObserverDependencies: () -> PanelAssistantFilterObserverRuntime.CapturedDependencies?,
    ) : this(null, null, captureObserverDependencies)

    private val maintenanceFence = GuardDbActivityMaintenanceFence()
    private lateinit var activityConfig: Config
    private var web: DashboardSurface? = null

    /** The surface as the system WebView, for WebView-only settings; null when a bundled engine draws it. */
    private val DashboardSurface.asWebView: WebView? get() = this as? WebView
    private var swipe: SwipeRefreshLayout? = null
    private var root: FrameLayout? = null                       // holds the swipe layout + fullscreen video
    private var lifecycleBar: HaLifecycleBar? = null            // native HA outage bar, lives inside `root`
    private var networkChip: HaNetworkChip? = null              // native "HA network slow" chip, same root
    private var substituteChip: DashboardSubstituteChip? = null // "Dashboard not found", same root

    /**
     * Marshals to the UI thread because the state machine is driven from the service's IO scope.
     * Registered for the activity's whole life, not just while a WebView exists, so the bar is correct
     * the moment one is built.
     */
    /**
     * A poke, not a payload: the bar re-reads the one source of truth. Marshals to the UI thread because
     * the state machine is driven from the service's IO scope.
     */
    private val haLifecycleListener: () -> Unit = {
        main.post { if (!destroyed) redrawLifecycleBar() }
    }

    private fun attachEntityFilterGrantListener() {
        val refresh = Runnable {
            if (!destroyed && BuiltinDashboard.ownsActivity(activityOwner) && web != null &&
                signInShownForUrl == null && !interstitialShown && !authLatched &&
                bridge.requiresEntityFilterGrantReload()
            ) {
                // Through the pacer's one load-start path, so the handshake watchdog covers this load too:
                // the grant changes when the session drops, which is when Home Assistant may refuse it.
                pacer.reload("entity filter grant changed")
            }
        }
        BuiltinDashboard.setFilterGrantListener(activityOwner) {
            main.removeCallbacks(refresh)
            main.post(refresh)
        }
    }

    /**
     * Run [action] once the translated text the native chips use is loaded. The first load takes seconds on a
     * slow panel, so the page never waits for it, and a chip must not read it on the main thread before then.
     */
    private fun whenTextReady(action: () -> Unit) {
        activityScope.launch {
            io.panelassistant.android.i18n.CatalogueLoader.assets(this@DashboardActivity).prepareNative(activityConfig.uiLanguage)
            if (!destroyed) action()
        }
    }

    private fun showVoiceOverlays() = whenTextReady {
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            io.panelassistant.android.assist.VoiceOverlays.show(this)
        }
    }

    private fun redrawLifecycleBar() {
        // Each owner supplies one atomic snapshot. Cached admission can explain a disconnected
        // dashboard even before the service has observed a lifecycle event.
        lifecycleBar?.update(io.panelassistant.android.sensors.HaLifecycleRuntime.snapshot())
        networkChip?.update(io.panelassistant.android.sensors.HaNetworkPathRuntime.snapshot(), activityConfig.dashboardNetworkWarning)
    }

    /** This renderer's admission and connection state; another activity's is never this one's. */
    private fun ownAdmission(): RendererAdmissionRuntime.Live? =
        RendererAdmissionRuntime.current()?.takeIf { it.owner == activityOwner }

    /** Drop the bar and chip with their container. Every content-view swap must reach here, or they outlive their root. */
    private fun detachLifecycleBar() {
        lifecycleBar?.detach()
        lifecycleBar = null
        networkChip?.detach()
        networkChip = null
        substituteChip?.detach()
        substituteChip = null
    }

    private fun updateSubstituteChip() {
        val owned = homeDashboardResolution?.takeIf { it.owner == homeDashboardOwner(activityConfig) }
        substituteChip?.update(owned?.owner?.configuredPath.orEmpty(), owned?.resolution)
    }
    // The colour-scheme policy baked into the live WebView's document-start script. Document-start
    // scripts cannot be replaced in an existing WebView, so a policy change rebuilds it (below).
    private var dashboardThemeSignature = DashboardTheme.DEFAULT
    private var dashboardThemePolicy: String? = null
    // Whether the live page was told the panel hosts its Assist button: the frontend asks once per load.
    private var dashboardNativeAssist: Boolean? = null
    private var dashboardAssistChanges: AutoCloseable? = null
    private var profileZoomChanges: AutoCloseable? = null
    // The credential the renderer last built or re-admitted a dashboard with. Kept across a teardown: a
    // refused login belongs to it, and changing it is the consent that lets the renderer ask again.
    private var builtAuthOwner: HaAuthOwner? = null
    private var customView: View? = null                        // active onShowCustomView (fullscreen) view
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    // --- long-run reliability state (all touched on the main thread only) ---
    private val main = Handler(Looper.getMainLooper())
    private var later: (() -> Unit, Long) -> Unit = { action, delayMs -> main.postDelayed(action, delayMs) }
    // Created at the first page request, never to end one: a dashboard that never asked holds nothing.
    private var pageMicrophoneOwner: DashboardPageMicrophone? = null
    /** The current WebView's pages run the page media script, so the owner's microphone mute reaches them. */
    private var pageMediaInstalled = false

    /** The owner's microphone mute changed: hold the page's tracks silent, or end a call the mute cannot reach. */
    private fun applyMicrophoneMuteToPage() {
        val muted = activityConfig.microphoneMute
        val owner = pageMicrophoneOwner
        when {
            pageMicrophoneAdmitted() -> web?.evaluate(pageMicrophoneMuteJs(muted), null)
            // A grant cannot be withdrawn and nothing on this page can silence it: the reload ends the call.
            owner?.granted == true -> pacer.reload("microphone muted on a page the mute cannot reach")
            // A request still waiting for the wake word to let go is refused now, not granted when it does.
            else -> owner?.end()
        }
    }
    private fun pageMicrophone(): DashboardPageMicrophone = pageMicrophoneOwner
        ?: DashboardPageMicrophone(main, getSystemService(android.media.AudioManager::class.java), ::pageMicrophoneAdmitted)
            .also { pageMicrophoneOwner = it }

    /** A page may have the microphone unless the owner mutes and nothing on this WebView can hold the page silent. */
    private fun pageMicrophoneAdmitted(): Boolean = !(activityConfig.microphoneMute && !pageMediaInstalled)
    // Camera trial: the permission dialog may only be raised from an observably resumed activity, and
    // AndroidX reports RESUMED only after onResume returns; this gate holds a signal that lands too
    // early or while paused and delivers it at the lifecycle's own ON_RESUME.
    private val cameraPromptDelivery = io.panelassistant.android.camera.CameraPromptDelivery { requestCameraPermissionIfNeeded() }
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bridge = DashboardFrontendBridge(main, activityScope, object : DashboardFrontendBridge.Host {
        override fun rendererCurrent(generation: Long) = this@DashboardActivity.rendererCurrent(generation)
        override fun routeCurrent() = rendererRoute?.let { HaConnectionRoutes.isCurrent(activityConfig, it) } == true
        override fun currentWeb() = web
        override fun frontendConnected() = this@DashboardActivity.frontendConnected
        override val hasSplashscreen get() = loadingScreen != null
        override fun onFrontendLoaded(generation: Long, session: ExternalBusController.Session) =
            revealDashboard(generation, session)
        override fun onFrontendRecovery() { loadingScreen?.dismiss() }
        override fun entityFilterLease() = entityGate.entityFilterLease
        override fun prepareObserverDocument(view: DashboardSurface, lease: EntityFilterTelemetry.Lease?) =
            entityGate.prepareObserverDocument(view, lease)
        override fun onConnectionStatus(
            event: ExternalBusProtocol.ConnectionEvent,
            generation: Long,
            session: ExternalBusController.Session,
        ) = this@DashboardActivity.onConnectionStatus(event, generation, session)
        override fun onThemeUpdate(generation: Long, session: ExternalBusController.Session) =
            captureDashboardTheme(generation, session)
        override fun onAuthRejected(generation: Long) = this@DashboardActivity.onAuthRejected(generation)
        override fun onNotificationActions(bounds: Pair<Double, Double>?) {
            val view = web?.view
            val position = IntArray(2)
            view?.getLocationOnScreen(position)
            val band = if (bounds != null && view != null)
                (position[1] + (bounds.first * view.height).toInt())..(position[1] + (bounds.second * view.height).toInt()) else null
            CompactNotice.clearBottomActions(window.decorView, band)
        }
        override fun openConfigScreen() {
            startActivity(Intent(this@DashboardActivity, ConfigActivity::class.java).putExtra("path", "/configure"))
        }
        override fun nativeAssist() = dashboardNativeAssist == true
        override fun showAssist(request: ExternalBusProtocol.Incoming.AssistShow) = startDashboardAssist(request)
        override fun onNavigateCompleted(path: String, success: Boolean) = onBusNavigateCompleted(path, success)
        override fun onNavigateChosen(path: String) = onBridgeNavigateChosen()
    }, observerFactory = createObserverFactory())

    private fun createObserverFactory(): ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)? {
        // Gate initialization follows the bridge. Resolve it only for this prospective document.
        val captureDependencies = captureObserverDependencies
        if (captureDependencies != null) {
            return { lease ->
                val dependencies = captureDependencies()
                if (dependencies == null) null else EntityObserverDocumentBridge.create(entityGate, lease, dependencies)
            }
        }
        if (observerAppliedAuthority == null) return null
        val captureNative = captureObserverNativeFactory ?: return null
        return { lease ->
            val nativeFactory = captureNative()
            if (nativeFactory == null) null else EntityObserverDocumentBridge.create(entityGate, lease, nativeFactory)
        }
    }
    private var newIntentJob: Job? = null
    private var rendererCreateJob: Job? = null
    private var rendererCreateSequence = 0L
    private var rendererCreateHomePath: String? = null
    // A setting changed while a reconcile was under way: reconcile once more when it ends, rather than
    // replacing it and dropping the navigate or reload its relaunch carried.
    private var reconcileAgain = false
    // The route epoch moved; the next reconcile re-admits. Kept until one consumes it, so a cancelled
    // reconcile cannot lose it.
    private var routeChangePending = false
    private val rendererGate = RendererGenerationGate()
    private var rendererGeneration = 0L
    private var activityOwner = 0L
    private var countedInHomeTask = false
    private var dashboardIsTopResumed = false
    private var conn: ConnectivityManager? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRecovery: NetworkRecoveryGate? = null
    // Set in onDestroy. Bridge/network callbacks marshal onto the main thread, so one of their posts can
    // land AFTER onDestroy's removeCallbacksAndMessages and re-arm the self-perpetuating watchdog on a
    // dead activity. Every posted handler checks this first so nothing runs (or re-schedules) post-destroy.
    @Volatile private var destroyed = false
    private var rendererRoute: HaConnectionRoute? = null
    private val rendererPowerListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // Configuration is an ordinary input: the route epoch (a failover, or a new address or credential)
        // and every setting the renderer bakes in or was admitted with go to the one reconcile.
        if (key == HaConnectionRoutes.EPOCH_KEY) runOnUiThread { routeChangePending = true; reconcileConfiguration() }
        if (key != null && rendererReconcilesOnChange(key, android.os.Build.VERSION.SDK_INT)) runOnUiThread { reconcileConfiguration() }
        if (key in SettingsRegistry.rendererDeferredKeys(android.os.Build.VERSION.SDK_INT)) runOnUiThread { publishPendingSettings() }
        if (key == "dashboard_network_warning") runOnUiThread { if (!destroyed) redrawLifecycleBar() }
        // The owner's microphone mute reaches a call already on the page at once, not at its next load.
        if (key == "microphone_mute") runOnUiThread {
            if (!destroyed && ::activityConfig.isInitialized) applyMicrophoneMuteToPage()
        }
        if (key == "prevent_idle_dim") {
            runOnUiThread {
                if (!destroyed && ::activityConfig.isInitialized) applyRendererScreenPolicy()
            }
        }
        // Whoever stored it (a settings page, a Panel Assistant entity, an import), the bars follow at once.
        if (key == "dashboard_fullscreen") {
            runOnUiThread { if (!destroyed && ::activityConfig.isInitialized) applyFullscreen() }
        }
        // A persisted theme change has to reach whatever is on the display NOW. Without this only a
        // SYSTEM uiMode change redrew anything, so a panel switched between light and dark from its own
        // settings left an installed compatibility or recovery screen on the old palette and artwork —
        // and the two WebView-drawn pages bake their colours into static HTML, so they stayed stale
        // even where the system change did redraw the native ones.
        // The Ambient verdict and auto-brightness both move the effective theme without touching
        // `dashboard_theme` itself, so they redraw the same surfaces.
        if (key == "dashboard_theme_dark" || key == "dark_mode" || key == "dashboard_theme" ||
            key == "dashboard_theme_ambient_dark" || key == "auto_brightness"
        ) {
            runOnUiThread { if (!destroyed) statusScreens.convergeStatusTheme() }
        }
        // Camera trial: the runtime permission is requested only once the setting is on,
        // and only as a direct result of that switch turning on — never before, never as a side effect.
        // camera_enabled needs no branch here: the service's camera owner republishes
        // CameraPermissionPrompt on that change, asynchronously on its own lane, and the prompt's
        // listener — registered below while this activity is resumed — is what raises the dialog.
        // Asking on the raw preference change raced that publication and could see nothing to ask.
    }

    // Stored so onDestroy can clear it by identity — an old instance destroyed after a new one's onCreate
    // must not wipe the new instance's registration (see BuiltinDashboard.clearScreenListener).
    private val screenListener: (Boolean) -> Unit = { awake -> runOnUiThread { pacer.onScreenChanged(awake) } }
    private val rendererScreenHold = windowRendererScreenHold(this, { activityConfig.preventIdleDim }) { Log.i(TAG, it) }
    /**
     * The renderer's phase ([RendererPhase]); every change goes through [on].
     *
     * [on] is the one place the phase is published, with the event that moved it: whether the frontend is
     * connected to [RendererAdmissionRuntime] (so `/api/v1/status`, `/api/v1/diag`, the info card and the
     * cannot-reach notice learn it, and whether a drop was the page's own or one the app caused), a refused
     * login to [BuiltinDashboard] (the `:8888` health warning), and the cover, which stands only while the
     * phase is reconnecting or latched. The initial value is never published, so the pre-`onCreate` phase
     * never publishes against an unacquired lease.
     */
    private var phase = RendererPhase.NONE
    private var themeObservationEpoch = 0L
    private var holdingFrame = false
    /** How many cards the held frame shows. */
    private var heldCards = 1
    private var copyFrame: (android.app.Activity, View?, (android.graphics.Bitmap?) -> Unit) -> Unit = ::copyDashboardFrame
    private var newLoadingScreen: (AppCompatActivity, Config) -> DashboardCover = ::DashboardLoadingScreen
    // The loading surface sits immediately above the WebView, below lifecycle and network notices.
    private val loadingScreen get() = (root as? ViewGroup)?.getChildAt(1) as? DashboardCover

    /** Make [container] the page's root, still under whatever covers the launch screen or page it replaces. */
    private fun replaceRoot(container: FrameLayout) {
        val cover = root as? DashboardLoadingScreen ?: loadingScreen
        cover?.dismiss()
        if (cover != null && !authLatched) container.addView(cover, 1)
        root = container
    }

    private fun revealDashboard(generation: Long, session: ExternalBusController.Session) {
        val screen = loadingScreen ?: return
        revealWhenDrawn(generation, session, screen, SystemClock.elapsedRealtime() + CARDS_WAIT_MS)
    }

    /**
     * Home Assistant says it has loaded while the dashboard is still empty, for several seconds on a slow panel.
     * Uncover it once a card is drawn, or, under its own held frame, once as many are drawn as the frame shows.
     */
    private fun revealWhenDrawn(generation: Long, session: ExternalBusController.Session, screen: DashboardCover, deadline: Long) {
        val view = web ?: return
        if (!bridge.current(generation, session) || screen !== loadingScreen) return
        view.evaluate(DRAWN_CARDS_JS) { result ->
            val drawn = result?.toIntOrNull() ?: NOT_A_DASHBOARD
            val wanted = if (screen is DashboardHeldFrame) heldCards else 1
            if (drawn in 0 until wanted && SystemClock.elapsedRealtime() < deadline) {
                later({ revealWhenDrawn(generation, session, screen, deadline) }, CARDS_POLL_MS)
            } else {
                // The page can precede the compositor. Only uncover this document once it can draw.
                view.whenDrawable { if (bridge.current(generation, session) && screen === loadingScreen) screen.reveal() }
            }
        }
    }

    /**
     * Cover the load that just started. A dashboard already [shown] stays on screen as its own last frame,
     * whatever reloads it; the flower stands only where there is no dashboard to keep.
     */
    private fun coverLoad(shown: Boolean) {
        val screen = loadingScreen
        when {
            screen != null -> screen.opening(pacer.screenAwake)
            shown && pacer.screenAwake -> holdDashboardFrame() // a dark screen has no picture to hold
            !holdingFrame -> addCover(newLoadingScreen(this, activityConfig))
        }
    }

    private fun addCover(cover: DashboardCover) {
        (root as? ViewGroup ?: return).addView(cover, 1)
        cover.opening(pacer.screenAwake)
    }

    /** Copy the page on screen, then cover the load, or the rebuilt WebView, that replaces it with that copy. */
    private fun holdDashboardFrame() {
        holdingFrame = true
        heldCards = 1
        val page = root
        web?.evaluate(DRAWN_CARDS_JS) { result -> result?.toIntOrNull()?.takeIf { it > 0 }?.let { heldCards = it } }
        // The bundled engine draws on its own surface, which a copy of this window would show as a hole.
        copyFrame(this, swipe.takeIf { web is WebView }) { frame ->
            holdingFrame = false
            // A rebuild that is still preparing leaves the old page's root up, to hand its cover to the new one.
            val rebuilding = phase == RendererPhase.NONE && root === page
            if (!destroyed && (phase == RendererPhase.LOADING || rebuilding) && loadingScreen == null) {
                addCover(frame?.let { DashboardHeldFrame(this, it) } ?: newLoadingScreen(this, activityConfig))
            }
        }
    }

    private fun on(event: RendererEvent) {
        val was = phase
        val value = was.after(event)
        // A pending evaluateJavascript callback belongs to the connection that started it. A
        // disconnect, page replacement or teardown must invalidate that callback before the
        // runtime clears its effective-theme observation, or the stale result can republish it.
        if (value != RendererPhase.CONNECTED) themeObservationEpoch++
        phase = value
        // A rebuilt WebView loads under the cover its predecessor had.
        if (value != RendererPhase.LOADING && value != RendererPhase.CONNECTED && event != RendererEvent.TORN_DOWN) {
            loadingScreen?.let { (root as? ViewGroup)?.removeView(it) }
        }
        if (RendererAdmissionRuntime.setFrontendConnected(activityOwner, value == RendererPhase.CONNECTED, event, phase = value) && !destroyed) {
            redrawLifecycleBar()
        }
        if ((was == RendererPhase.AUTH_LATCHED) != (value == RendererPhase.AUTH_LATCHED)) {
            BuiltinDashboard.setActivityAuthLatched(activityOwner, value == RendererPhase.AUTH_LATCHED)
            if (value != RendererPhase.AUTH_LATCHED) statusScreens.stopSignInAddressWatch()
        }
        if (value != RendererPhase.RECONNECTING) reconnectingSinceMs = 0L
        if (value != RendererPhase.RECONNECTING && value != RendererPhase.AUTH_LATCHED) webCover.hide()
    }
    private val frontendConnected get() = phase == RendererPhase.CONNECTED
    private val interstitialShown get() = phase == RendererPhase.RECONNECTING
    private val authLatched get() = phase == RendererPhase.AUTH_LATCHED
    private var clearedThisLoad = false
    private val pacer = createPacer()
    private var compatibilityJob: Job? = null
    private var compatibilityCheckingOwner: DashboardV2CompatibilityOwner? = null
    private var compatibilityReadyUrl: String? = null
    private var homeDashboardJob: Job? = null
    private var homeDashboardCheckingOwner: HomeDashboardResolutionOwner? = null
    private var homeDashboardResolution: OwnedHomeDashboardResolution? = null
    // Deliberate-navigation generation (see noteDeliberateDashboardNavigation) and the generation at
    // which the provisional cached page was chosen; correction applies only while they still match.
    private var dashboardNavigationEpoch = 0L
    private var provisionalHomeDashboardEpoch: Long? = null
    // Full dashboard route the app itself last aimed the page at. Frontend-observed navigation away
    // from it is the user moving, and outranks a pending cache correction.
    private var appNavigatedDashboardRoute: String? = null
    private val homeDashboardAttempts = HomeDashboardResolutionAttemptGate()
    private val admissionRetryPolicy = AdmissionRetryPolicy()
    private val statusScreens = createStatusScreens { tick, delay -> main.postDelayed(tick, delay) }
    /**
     * The status screens and the WebView cover, wired to this activity: one factory each, so a JVM test
     * builds exactly this wiring (above all, that their clocks stop while the screen is dark). [post] is
     * where a clock's next tick goes: [main] on a panel.
     */
    private fun createStatusScreens(post: (Runnable, Long) -> Unit) = DashboardStatusScreens(this, main, activityScope, admissionRetryPolicy, object : DashboardStatusScreens.Host {
        override val activityOwner get() = this@DashboardActivity.activityOwner
        override val destroyed get() = this@DashboardActivity.destroyed
        override val hasWeb get() = web != null
        override fun teardownWeb() = this@DashboardActivity.teardownWeb()
        override var root: FrameLayout?
            get() = this@DashboardActivity.root
            set(value) { this@DashboardActivity.root = value }
        override fun detachLifecycleBar() = this@DashboardActivity.detachLifecycleBar()
        override fun activeNetworkPresent() = conn?.activeNetwork != null
        override fun retryAdmission(resetBackoff: Boolean) = this@DashboardActivity.retryAdmission(resetBackoff)
        override fun onAdmissionRetryDue() {
            if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner) || authLatched) return
            Log.i(TAG, "renderer admission auto-retry firing")
            // A provisional cached dashboard is already rendering: retry the live resolution behind it
            // without invalidating what the user is watching. Everything else keeps the original
            // clear-and-rebuild retry.
            if (homeDashboardResolution?.confirmed == false) {
                buildAndLoad(activityConfig)
            } else {
                retryAdmission(resetBackoff = false)
            }
        }
        // No native status screen is installed, so the only ha-paneld-owned surfaces that can be on
        // screen are the two pages drawn into the dashboard WebView. Re-issue whichever is showing.
        override fun redrawCoverPage() {
            if (authLatched) renderAuthLatchPage() else if (interstitialShown) reissueReconnecting()
        }
    }, screenAwake = { pacer.screenAwake }, postWaiting = post)
    private val entityGate = createEntityGate()

    private fun createEntityGate() = DashboardEntityGate(this, main, activityScope, statusScreens, object : DashboardEntityGate.Host {
        override val activityOwner get() = this@DashboardActivity.activityOwner
        override val destroyed get() = this@DashboardActivity.destroyed
        override val screenAwake get() = pacer.screenAwake
        override fun buildAndLoad(config: Config) = this@DashboardActivity.buildAndLoad(config)
        override fun teardownWeb() = this@DashboardActivity.teardownWeb()
        override fun reconcile() = this@DashboardActivity.reconcileConfiguration()
    }, appliedAuthority = observerAppliedAuthority)

    /** Endpoint the on-panel Home Assistant sign-in is currently showing, so a relaunch does not restart it. */
    private var signInShownForUrl: String? = null

    private val compatibilityAttempts = DashboardV2AttemptGate()
    // Auth-failure latch. A terminal login-settings rejection (refresh token/client id, repeated
    // auth-invalid from the frontend) must not become an infinite reload loop on an unattended panel —
    // no unchanged retry can repair it. Latch: stop the retry machinery and show a clear on-panel
    // message naming the fix. Unlatched by a new load (reload/navigate, config change) or a
    // successful connect. Transient failures (HA down) never count toward the latch.
    private var authInvalids = 0
    private var refreshRejects = 0
    // Idle return-to-home: after N minutes with no touch (configurable, 0 = off), navigate the frontend
    // back to the home dashboard via the bus — cheaper than a reload, bounds history growth from casual
    // navigation, and snaps a wandering kiosk back where it belongs.
    private var lastTouchAt = 0L
    private val idleCheck = Runnable { onIdleCheck() }
    private val idleUnresolvedNotice = DashboardIdleReturnPolicy.UnresolvedNotice()
    private val idleReturnLatch = DashboardIdleReturnPolicy.ReturnLatch()
    /** When the reconnecting cover first went up, for its "unreachable for" hero; 0 while it is down. */
    private var reconnectingSinceMs = 0L
    // The cover over the WebView: up only while the phase is reconnecting or latched (see [phase]).
    private val webCover by lazy { createWebCover { tick, delayMs -> main.postDelayed(tick, delayMs) } }
    private fun createWebCover(post: (Runnable, Long) -> Unit) = DashboardWebCover(this, main, screenAwake = { pacer.screenAwake }, post = post)
    private val reconnectSurfaceDark = { StatusSurface.darkFor(this, activityConfig) }
    private fun showWebCover(fill: (StatusSurface) -> Unit) =
        webCover.show(swipe?.parent as? ViewGroup, reconnectSurfaceDark(), fill)
    // The main-frame document the dashboard WebView is actually showing (onPageCommitVisible), or null
    // before its first. A retry decides reload() versus a fresh load from this; see retryNeedsFreshLoad.
    private val shownPage = ShownPageTracker()
    // Which renderer settings the dashboard on screen shows, published as BuiltinDashboard.pendingRendererSettings.
    private val embodiment = RendererEmbodiment()

    private fun rendererValues(include: (RendererApply) -> Boolean): Map<String, String> {
        val sdk = android.os.Build.VERSION.SDK_INT
        return SettingsRegistry.rendererDeferredKeys(sdk).filter { include(SettingsRegistry.rendererApply(it, sdk)) }
            .associateWith { rendererShownValue(activityConfig, it) }
    }

    private fun publishPendingSettings() {
        if (destroyed || !::activityConfig.isInitialized) return
        BuiltinDashboard.setPendingRendererSettings(activityOwner, embodiment.pending(rendererValues { true }))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 9 and older return to a live HOME-task dashboard with the HOME intent (builtinInHomeTask).
        countedInHomeTask = intent.isHomeLaunch()
        if (countedInHomeTask) BuiltinDashboard.homeTaskActivityCreated()
        if (maintenanceFence.stop(this)) return
        // Home stays put on Back: Android 11 finished this task root, dropping the panel onto Shelly's Stargate.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() = Unit })
        supportActionBar?.hide()
        holdFirstFrame()
        // Android 14's HOME role resolves at package granularity when one package exposes multiple HOME
        // activities: set-home-activity can report success for AdminLauncherActivity yet still resolve
        // DashboardActivity. Route an actual HOME intent according to the explicit Launcher app policy;
        // the app's own starts (component-explicit, or its marked HOME intent) foreground the dashboard.
        activityScope.launch {
            val config = readActivityStateOffMain { prepareStartupConfig(Config(this@DashboardActivity)) }
            if (!destroyed && !isFinishing) {
                // This visible start avoids arming Oreo's foreground deadline during cold class loading.
                PaneldService.start(this@DashboardActivity, fromVisibleActivity = true)
                initializeRenderer(config)
            }
        }
    }

    /** Keep Android's starting window up until there is something to draw, instead of showing an empty window. */
    private fun holdFirstFrame() {
        val content = findViewById<android.view.View>(android.R.id.content)
        val giveUpAt = SystemClock.uptimeMillis() + FIRST_FRAME_HOLD_MS
        content.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (root == null && !isFinishing && SystemClock.uptimeMillis() < giveUpAt) return false
                content.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
    }

    /** The settings the first page opens with, read off the main thread before the renderer starts. */
    private fun prepareStartupConfig(config: Config): Config {
        // After an app update Android 8.1 starts this HOME activity before the service, so the first page
        // would read a store the service has not yet migrated. The migration is lock-guarded and idempotent.
        config.migrateLiveStore()
        // Android may launch this HOME activity directly after a package replacement,
        // bypassing MainActivity. Repair HOME before the service can crash.
        runCatching {
            SystemController(AndroidSystemEnv(this)).applyLauncherHomePolicy(
                config.launcherPackage, config.dashboardPackage, config.builtInRendererReady(),
            )
        }.onFailure { Log.w(TAG, "dashboard HOME policy apply failed", it) }
        return config
    }

    private suspend fun initializeRenderer(config: Config) {
        if (intent.routesDashboardHomeToAdmin(config.launcherPackage, packageName)) {
            Log.i(TAG, "HOME invoked with Panel launcher selected — opening it")
            fallbackToLauncher()
            return
        }
        activityOwner = BuiltinDashboard.acquireActivityOwner()
        BuiltinDashboard.setBackHandler(activityOwner) { onMain(::goBackInHistory) == true }
        BuiltinDashboard.setSnapshotCapture(activityOwner) { timeoutMs -> captureWindowSnapshotPng(timeoutMs) }
        PanelGestureRuntime.setPage(activityOwner, gesturePage)
        if (dashboardIsTopResumed) {
            BuiltinDashboard.setActivityForeground(activityOwner, true)
        }
        if (!config.builtInRendererReady()) {
            // A configured URL with no credential is the one not-ready state that can fix itself: the
            // on-panel Home Assistant sign-in produces the missing token. Bouncing here instead is what
            // made first-run unfinishable from the panel — the sign-in screen lives past this gate, so
            // the gate was refusing entry to the only thing that could satisfy it.
            if (haSignInPending(config.haUrl, config.haToken, config.haRefreshToken)) {
                Log.i(TAG, "Home Assistant URL set without credentials — continuing to the on-panel sign-in")
            } else {
                // We're a HOME activity: never finish to a blank home. With no URL/auth to render, hand off
                // to ha-paneld's first-run QR/configure surface, not the admin launcher grid. A clean install
                // must be usable from the physical panel without ADB/debug handholding.
                Log.w(TAG, "built-in renderer not ready — opening the first-run configure surface instead")
                fallbackToFirstRunSurface()
                return
            }
        }
        if (config.builtInRendererReady()) {
            val launch = DashboardLoadingScreen(this, config)
            root = launch
            setContentView(launch)
        }
        var filterEpoch = entityGate.filterPreparationEpoch
        var prepared = entityGate.prepareEntityFilter(config)
        while (!destroyed && filterEpoch != entityGate.filterPreparationEpoch) {
            filterEpoch = entityGate.filterPreparationEpoch
            prepared = entityGate.prepareEntityFilter(config)
        }
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        // onNewIntent may have arrived while preparation was suspended, before activityConfig existed.
        // Its epoch forced a fresh preparation; honor its latest HOME and readiness state as well.
        if (intent.routesDashboardHomeToAdmin(config.launcherPackage, packageName)) {
            fallbackToLauncher()
            return
        }
        if (!config.builtInRendererReady() && !haSignInPending(config.haUrl, config.haToken, config.haRefreshToken)) {
            fallbackToFirstRunSurface()
            return
        }
        activityConfig = config
        activityConfig.registerChangeListener(rendererPowerListener)
        // Whether the panel can take the Assist button is decided by the voice service; a page built on the
        // old answer is rebuilt, since the frontend asks only when it loads.
        watchProfileZoom()
        rememberAssistAnswer()
        dashboardAssistChanges = io.panelassistant.android.assist.DashboardAssist.onChange {
            rememberAssistAnswer()
            runOnUiThread { if (!destroyed) reconcileConfiguration() }
        }
        publishPendingSettings()
        // A resume during the suspended preparation returned early: catch up foreground (else ~300 s of dashboard_background) and the voice overlays.
        BuiltinDashboard.setActivityForeground(activityOwner, dashboardIsTopResumed)
        showVoiceOverlays()
        // The service's camera owner publishes the prompt state on its own lane; the listener posts
        // to main (never inline) and the delivery gate defers to the lifecycle's ON_RESUME, which is
        // the first point AndroidX reports RESUMED. Registering fires at once if an ask is already due.
        lifecycle.addObserver(
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_RESUME -> cameraPromptDelivery.onResumed()
                    androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> {
                        cameraPromptDelivery.onPaused()
                        io.panelassistant.android.camera.CameraPermissionPrompt.activityPaused()
                    }
                    else -> Unit
                }
            },
        )
        io.panelassistant.android.camera.CameraPermissionPrompt.setListener {
            main.post { if (!destroyed) cameraPromptDelivery.onSignal() }
        }
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            cameraPromptDelivery.onResumed()
            NativeLocale.apply(config.uiLanguage)
            applyFullscreen()
            applyZoom()
        }
        applyRendererScreenPolicy()
        entityGate.configureEntityFilter(config, prepared)
        // Freeze the WebView when the panel screen is off (CPU/heat/memory), and reload the moment
        // connectivity returns if the frontend isn't connected — registered for the activity's lifetime.
        BuiltinDashboard.setScreenListener(screenListener)
        rendererScreenHold.attach { apply ->
            runOnUiThread { if (!destroyed && ::activityConfig.isInitialized) apply() }
        }
        attachEntityFilterGrantListener()
        BuiltinDashboard.setHaLifecycleListener(haLifecycleListener)
        pacer.start()
        val networkAvailable = registerNetworkCallback()
        lastTouchAt = SystemClock.elapsedRealtime()
        main.postDelayed(idleCheck, IDLE_CHECK_MS)
        if (networkAvailable) buildAndLoad(config) else statusScreens.showWaitingForNetwork()
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            resumeOwnsAdmissionVisibility(android.os.Build.VERSION.SDK_INT)) {
            onAdmissionVisibilityChanged(true)
        }
        pacer.settleIfCreatedDark()
    }

    /** Any touch (the WebView consumes them, but the activity sees them first) resets the idle clock. */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        lastTouchAt = SystemClock.elapsedRealtime()
        if (ev?.actionMasked == MotionEvent.ACTION_DOWN) {
            PanelTouchObserver.shared(this).noteActivityTouch()
            BuiltinDashboard.noteTouch()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        if (countedInHomeTask) BuiltinDashboard.homeTaskActivityDestroyed()
        destroyed = true
        compatibilityAttempts.invalidate()
        homeDashboardAttempts.invalidate()
        activityScope.cancel()
        statusScreens.stopSignInAddressWatch()
        if (::activityConfig.isInitialized) activityConfig.unregisterChangeListener(rendererPowerListener)
        dashboardAssistChanges?.close()
        profileZoomChanges?.close()
        io.panelassistant.android.camera.CameraPermissionPrompt.setListener(null)
        pacer.wakeMediaRecovery.close()
        rendererGate.close()
        entityGate.stopLease()
        PanelGestureRuntime.clearPage(activityOwner)
        BuiltinDashboard.releaseActivityOwner(activityOwner)
        BuiltinDashboard.clearScreenListener(screenListener)
        rendererScreenHold.detach()
        BuiltinDashboard.clearHaLifecycleListener(haLifecycleListener)
        netCallback?.let { cb -> runCatching { conn?.unregisterNetworkCallback(cb) } }
        main.removeCallbacksAndMessages(null)
        teardownWeb()
        super.onDestroy()
    }

    /** Fully release the WebView so a long-lived process doesn't leak it: stop background loading,
     *  retire native bridge authority, destroy. `resumeTimers()` is process-global and pauseTimers() may have been
     *  called on a screen-off — without this, an activity destroyed while dark would leave JS timers
     *  frozen for every future WebView in this forever process (a never-blank violation). An activity a
     *  later one has replaced leaves them alone: that one owns them now, and may have frozen its own page. */
    private fun teardownWeb() {
        pageMicrophoneOwner?.end()
        ++rendererCreateSequence
        rendererCreateJob?.cancel()
        rendererCreateJob = null
        rendererCreateHomePath = null
        rendererRoute = null
        signInShownForUrl = null // the sign-in WebView is going away; a later call must rebuild it
        pacer.wakeMediaRecovery.invalidate()
        rendererGate.invalidate()
        bridge.teardown()
        pacer.stop()
        detachLifecycleBar()
        customView?.let { view -> runCatching { root?.removeView(view) } }
        runCatching { customViewCallback?.onCustomViewHidden() }
        customView = null
        customViewCallback = null
        web?.let { w ->
            if (!BuiltinDashboard.ownedByAnother(activityOwner)) runCatching { w.resumeTimers() }
            bridge.retireView(w)
            runCatching { w.loadUrl("about:blank") }
            (w.view.parent as? ViewGroup)?.removeView(w.view)
            runCatching { w.destroy() }
        }
        web = null
        shownPage.forget()
        on(RendererEvent.TORN_DOWN)
        swipe = null
    }

    private fun rendererCurrent(generation: Long, view: Any? = null): Boolean =
        !destroyed && BuiltinDashboard.ownsActivity(activityOwner) &&
            rendererGate.owns(generation) && (view == null || web === view)

    private fun rotateBusDocument(view: DashboardSurface, config: Config, generation: Long): Boolean = try {
        bridge.openDocumentForNavigation(view, config, generation)
        true
    } catch (error: ExternalV2BridgeUnavailable) {
        Log.e(TAG, "secure V2 listener attachment failed", error)
        showDashboardBlocked(
            getString(R.string.home_assistant_stopped_loading),
            getString(R.string.home_assistant_stopped_loading_detail),
            AdmissionOutcome.BRIDGE_ATTACH_FAILED,
        )
        false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (maintenanceFence.stop(this)) return
        pacer.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (maintenanceFence.stop(this)) return
        pacer.onLowMemory()
    }

    /** Hand off to ha-paneld's admin launcher and finish — the never-strand fallback for a missing
     *  WebView or a crash-looping renderer. */
    private fun fallbackToLauncher() {
        statusScreens.cancelAdmissionAutoRetry()
        runCatching {
            startActivity(Intent(this, AdminLauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.e(TAG, "admin-launcher fallback failed: ${it.message}") }
        finish()
    }

    /** Hand off to MainActivity's wordmark + QR/configure page. This is the required first visible
     *  surface for a fresh install or cleared configuration; the admin launcher is only for explicit
     *  panel-admin entry and crash/recovery administration. */
    private fun fallbackToFirstRunSurface() {
        statusScreens.cancelAdmissionAutoRetry()
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.e(TAG, "first-run surface fallback failed: ${it.message}") }
        finish()
    }

    /** Allow a renderer rebuild if within budget. The budget lives in [BuiltinDashboard] (process-
     *  global), NOT here: fallbackToLauncher() finishes this instance and the kiosk/watchdog return
     *  loop starts a fresh one — a per-instance counter would reset every relaunch, turning a reliably
     *  crashing page into an infinite fallback/relaunch churn. Exhaustion engages the renderer latch
     *  ([BuiltinDashboard.rendererLatched]), which suppresses automatic relaunches for a cooldown. */
    private fun allowRebuild(): Boolean =
        BuiltinDashboard.consumeRebuildBudget(SystemClock.elapsedRealtime())

    /** Rebuild the dashboard after its renderer died, or wait for the activity's next start when it is
     *  stopped. A rebuild while another app is in front, or the screen is off, blocked the main thread for
     *  about 8 s on the bench X2i and raised an ANR dialog over that app (2026-10-03). The crash budget is
     *  spent only when the rebuild runs, so a deferred crash costs one attempt at the start that runs it.
     *  Any other path that rebuilds first (a relaunch intent, a setting change) leaves nothing to do. */
    private fun rebuildAfterCrash() {
        if (destroyed) return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            Log.i(TAG, "renderer gone while the dashboard is stopped; rebuilding when it next starts")
            lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                    owner.lifecycle.removeObserver(this)
                    rebuildAfterCrash()
                }
            })
            return
        }
        if (web != null) return
        if (allowRebuild()) {
            BuiltinDashboard.recordRendererReload(SystemClock.elapsedRealtime()) // involuntary crash rebuild
            buildAndLoad(activityConfig)
        } else { Log.e(TAG, "renderer crash-looping — falling back to admin launcher"); fallbackToLauncher() }
    }

    /** A singleTask relaunch reaching the live renderer means one of three things, disambiguated here:
     *  a **navigate** ([BuiltinDashboard.navPath] set — one-shot, consumed), an explicit **reload**
     *  ([BuiltinDashboard.consumeReloadRequest] — set by reloadDashboard / a credential change), or a
     *  plain **bring-to-foreground** (the kiosk/watchdog return loops). A healthy foregrounded page is
     *  left untouched — snapping back from Recents must not blank the dashboard with a full reload. */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (maintenanceFence.stop(this)) return
        setIntent(intent)
        entityGate.supersedePreparation()
        newIntentJob?.cancel()
        newIntentJob = activityScope.launch { reconcile(intent) }
    }

    /** A renderer setting or the route epoch changed: reconcile with no intent, after any reconcile under way. */
    private fun reconcileConfiguration() {
        if (destroyed || !::activityConfig.isInitialized || !BuiltinDashboard.ownsActivity(activityOwner)) return
        if (newIntentJob?.isActive == true) { reconcileAgain = true; return }
        newIntentJob = activityScope.launch { reconcile(null) }
    }

    private suspend fun reconcile(intent: Intent?) {
        handleNewIntent(intent)
        while (reconcileAgain && !destroyed) {
            reconcileAgain = false
            handleNewIntent(null)
        }
    }

    /** Reconcile what the live renderer embodies with the configuration, then act on [intent]: a navigate,
     *  an explicit reload or a plain return to the foreground. Null [intent] is a configuration change alone. */
    private suspend fun handleNewIntent(intent: Intent?) {
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        if (!::activityConfig.isInitialized) return // the changed epoch makes initial preparation repeat
        val filterEpoch = entityGate.filterPreparationEpoch
        val config = activityConfig
        if (intent.routesDashboardHomeToAdmin(config.launcherPackage, packageName)) {
            Log.i(TAG, "HOME invoked with Panel launcher selected — opening it")
            fallbackToLauncher()
            return
        }
        if (!config.builtInRendererReady()) {
            // Same escape as onCreate. This path matters just as much: saving a Home Assistant URL from
            // the browser relaunches this singleTask activity, so a running panel arrives HERE rather
            // than in onCreate, and bouncing would undo the save the user just made.
            if (haSignInPending(config.haUrl, config.haToken, config.haRefreshToken)) {
                Log.i(TAG, "Home Assistant URL set without credentials — continuing to the on-panel sign-in")
            } else {
                // Same never-strand guard as onCreate: the URL was cleared while we were running — a load
                // would strand the built-in renderer without a usable authenticated route. Return to the
                // QR/configure surface so the user can repair the panel from a browser.
                Log.w(TAG, "built-in renderer no longer ready — opening the first-run configure surface instead")
                fallbackToFirstRunSurface()
                return
            }
        }
        val prepared = entityGate.prepareEntityFilter(config)
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner) || filterEpoch != entityGate.filterPreparationEpoch) return
        val normalizedUrl = config.haEffectiveUrl.trim().trimEnd('/')
        if (haSignInPending(config.haUrl, config.haToken, config.haRefreshToken)) {
            if (signInShownForUrl == normalizedUrl && web != null) {
                Log.i(TAG, "on-panel sign-in still pending — keeping the live sign-in WebView")
            } else {
                buildAndLoad(config)
            }
            return
        }
        // Document-start scripts cannot be replaced in an existing WebView, so a filter-set, learning-mode or
        // theme-policy change rebuilds only the WebView, keeping the service and the process alive. Before a
        // dashboard WebView exists, the build to come bakes whatever is configured then.
        val dashboardBuilt = web != null && phase != RendererPhase.SIGN_IN
        val causes = rendererRebuildCauses(
            routeChanged = routeChangePending,
            // The current WebView is the bare sign-in page: its client only permits the OAuth navigation and it
            // carries no dashboard bridge, so loading the dashboard into it would loop the sign-in.
            signedIn = signInShownForUrl != null,
            embodied = RendererConfiguration(
                admittedUrl = compatibilityReadyUrl,
                homeOwner = homeDashboardResolution?.owner ?: homeDashboardCheckingOwner,
                authOwner = builtAuthOwner,
                filter = entityGate.preparedSignature.takeIf { dashboardBuilt },
                theme = dashboardThemeSignature.takeIf { dashboardBuilt },
                themePolicy = dashboardThemePolicy.takeIf { dashboardBuilt },
                nativeAssist = dashboardNativeAssist.takeIf { dashboardBuilt },
            ),
            wanted = RendererConfiguration(
                admittedUrl = normalizedUrl,
                homeOwner = homeDashboardOwner(config),
                authOwner = config.haAuthSnapshot().stableOwner(),
                filter = prepared.signature,
                theme = config.dashboardThemeEffective,
                themePolicy = config.dashboardTheme,
                nativeAssist = io.panelassistant.android.assist.DashboardAssist.offered(config::dashboardAssistRemembered),
            ),
        )
        routeChangePending = false
        // The page does not embody its home dashboard, only where it goes next: a change to it alone resolves
        // the new home behind the connected page rather than rebuilding behind a status screen.
        val shownHome = homeDashboardResolution?.resolution?.path?.takeIf {
            intent == null && phase == RendererPhase.CONNECTED && causes == listOf(RendererRebuildCause.HOME_DASHBOARD)
        }
        if (shownHome != null) {
            resolveHomeBehindPage(config, shownHome)
        } else if (causes.isNotEmpty()) {
            rebuildFor(causes, config, prepared, reconciling = intent == null)
            return
        }
        if (!dashboardBuilt && prepared.signature != entityGate.preparedSignature) {
            // Configuring releases a native filter hold; the build it was holding back then starts here, or
            // nothing would, since the hold's own retry stops with it. That build also serves a pending
            // navigate or reload (it loads the navigate target, and its load start satisfies the reload).
            val held = entityGate.awaitingServerSelection || entityGate.holdsRenderer(config)
            entityGate.configureEntityFilter(config, prepared)
            if (held && !entityGate.holdsRenderer(config)) { buildAndLoad(config); return }
        }
        // Nothing to rebuild: the dashboard WebView already embodies what this reconcile checks. The entity
        // filter's settings are not among them: the learner rebuilds for those once it has re-learned.
        if (web != null && phase != RendererPhase.SIGN_IN) {
            val sdk = android.os.Build.VERSION.SDK_INT
            embodiment.reconciled(
                rendererValues { it == RendererApply.REBUILD || it == RendererApply.READMIT }
                    // A home being resolved behind the page is on screen once its answer lands, not now.
                    .filterKeys { rendererReconcilesOnChange(it, sdk) && (shownHome == null || it != "home_dashboard") },
                connected = phase == RendererPhase.CONNECTED,
            )
            publishPendingSettings()
        }
        if (intent == null) {
            // Continue only an existing create admission; pending removals do not request a rebuild.
            rendererCreateHomePath?.takeIf { web == null }?.let { buildCompatibleAndLoad(config, it) }
            return
        }
        // The reload first, then the navigation: a reload clears any navigation accepted before it, so a navigation
        // taken after the reload was read is always the newer command. The load below satisfies only the reloads
        // counted here; one accepted later keeps its own relaunch.
        val observedReloads = BuiltinDashboard.reloadRequests()
        val reloadTake = BuiltinDashboard.takeReloadRequest()
        val navTake = BuiltinDashboard.takeNavPath()
        val nav = navTake.path
        val reloadReason = BuiltinDashboard.consumeReloadReason()
        val w = web
        val healthy = w != null && phase == RendererPhase.CONNECTED
        // A press clears earlier navigation, so a queued path is newer and takes precedence over home.
        val busTarget = if (reloadTake == true && healthy) nav ?: resolvedHomeDashboard(config) else null
        val reload = reloadTake != null && busTarget == null
        if (reload) statusScreens.announceDeliberateRestart(reloadReason)
        if (healthy && !reload) bridge.updateKioskPreference(config.dashboardNativeKiosk)
        if (nav == null && !reload && w == null && rendererCreateHomePath != null) {
            // A plain foreground intent superseded preparation. Explicit reload/navigation instead
            // keeps the normal announcement and retry-consent path below.
            buildCompatibleAndLoad(config, rendererCreateHomePath!!)
            return
        }
        if (busTarget != null) {
            Log.i(TAG, "dashboard button -> /$busTarget (bus)")
            sendBusNavigate(busTarget, replace = false)
            return
        }
        if (nav == null && !reload && healthy) return   // foreground-only: page is fine, nothing to do
        if (nav != null && !reload && healthy) {
            // Navigate on a healthy page: an instant bus re-navigate (same as idle-return), not a full
            // page load — the JS bundle + websocket stay live. It adds a history entry, so a voice Back
            // returns to the page it left.
            Log.i(TAG, "navigate -> /$nav (bus)")
            sendBusNavigate(nav, replace = false)
            return
        }
        // A plain return to the foreground (the kiosk and watchdog return loops, HOME) is not consent. It
        // never replays a refused login, never restarts a load already in flight and never re-runs admission
        // over a status screen, which owns its own retry. Only the reconnecting page, which only a fresh
        // load replaces, is loaded again at once.
        if (nav == null && !reload && phase != RendererPhase.RECONNECTING) return
        consentToRetry("new load") // a deliberate reload/navigate (or a config change) is the retry consent
        if (w == null) {
            // No WebView to navigate: keep the target for the build in progress, which loads it (currentUrl),
            // rather than drop it when that build is already under way. A newer navigation, or a reload's
            // clear, written since this one was taken stays in its place.
            BuiltinDashboard.handBackNavPath(navTake)
            buildAndLoad(config)
            return
        }
        // Re-apply force-dark (only set at WebView creation otherwise) and, on the no-system-dark-mode
        // panels, write the panel's dark_mode into HA's own per-device theme store before the fresh
        // load — that store is what actually re-renders HA (see selectedThemeJs; force-dark alone is a
        // no-op on HA). The write must precede loadUrl: localStorage is synchronous and origin-scoped,
        // so the reloaded frontend boots straight into the new scheme.
        w.asWebView?.let { applyDashboardForceDark(it, DashboardTheme.forcedDark(config.dashboardThemeEffective)) }
        val targetPath = nav ?: resolvedHomeDashboard(config)
            ?: return readmitForHomeDashboard(if (reload) "reload" else "relaunch")
        val url = ExternalAuthProtocol.dashboardUrl(config.haEffectiveUrl, targetPath)
        noteDeliberateDashboardNavigation(targetPath)
        noteAppNavigationTarget(targetPath)
        val generation = rendererGeneration
        // Same suppression as the seed in createWebView: while Dark/Light owns the `dark` field, a
        // dark_mode toggle must not write it as well. The policy's own document-start script re-applies
        // on the load this reload is about to start, so nothing is lost by staying out of the way.
        if (android.os.Build.VERSION.SDK_INT < 29 && !DashboardTheme.forces(config.dashboardThemeEffective)) {
            // The theme write must COMPLETE before the navigation — evaluateJavascript is async (queued
            // to the JS thread), and a loadUrl issued right after can tear the page down first, losing
            // the write. The result callback runs after evaluation, on the UI thread.
            w.evaluate(ExternalAuthProtocol.selectedThemeJs(activityConfig.darkMode, onlyIfAbsent = false)) {
                if (rendererCurrent(generation, w)) {
                    if (!rotateBusDocument(w, config, generation)) return@evaluate
                    bridge.expectPageStart(url)
                    w.loadUrl(url)
                }
            }
        } else {
            if (!rotateBusDocument(w, config, generation)) return
            bridge.expectPageStart(url)
            w.loadUrl(url)
        }
        pacer.loadStarted(satisfiesReloadsUpTo = observedReloads)
    }

    /**
     * The home dashboard changed under a connected page that shows [shown]: resolve the new one behind it, as
     * watchdog recovery does. The page stays until the answer lands; a different answer moves it over the
     * bus, a transient list failure retries quietly behind it, and a later change supersedes this one.
     */
    private fun resolveHomeBehindPage(config: Config, shown: String) {
        Log.i(TAG, "home dashboard changed — resolving it behind the connected page")
        invalidateHomeDashboardResolution()
        homeDashboardResolution = OwnedHomeDashboardResolution(
            homeDashboardOwner(config),
            EntityLearningProtocol.HomeDashboardResolution(shown, EntityLearningProtocol.HomeDashboardSource.CACHED),
            confirmed = false,
        )
        provisionalHomeDashboardEpoch = dashboardNavigationEpoch
        resolveHomeDashboardAndLoad(config)
    }

    private fun rememberAssistAnswer() {
        io.panelassistant.android.assist.DashboardAssist.answered()?.let { activityConfig.dashboardAssistRemembered = it }
    }

    /**
     * The dashboard's Assist button on a page that hands it to the panel: one voice turn on the assistant the
     * press asked for, listening straight away as press-to-talk does, off the main thread since it claims the
     * microphone. The turn's own overlay shows what follows; a press that cannot start one says why, so the
     * button never does nothing.
     */
    private fun startDashboardAssist(request: ExternalBusProtocol.Incoming.AssistShow) {
        activityScope.launch {
            val result = withContext(Dispatchers.IO) { io.panelassistant.android.assist.DashboardAssist.press(request.pipelineId) }
            Log.i(TAG, "dashboard Assist button (pipeline=${request.pipelineId ?: "default"}, listen=${request.startListening}): $result")
            val notice = io.panelassistant.android.assist.DashboardAssist.notice(result)
            if (notice != null && !destroyed) {
                android.widget.Toast.makeText(this@DashboardActivity, notice, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Rebuild the renderer once for every cause [handleNewIntent] found, resetting what they need. */
    private fun rebuildFor(
        causes: List<RendererRebuildCause>,
        config: Config,
        prepared: PreparedEntityFilter,
        reconciling: Boolean,
    ) {
        // A rebuild satisfies a pending reload request. The learner's reload lands here with its reason
        // pending: only it is a learning restart; a hand edit or a settings change announces as a lone one.
        val explicitReload = BuiltinDashboard.consumeReloadRequest()
        val explicitNavigate = BuiltinDashboard.navPath != null
        // The frontend caches hasAssist for one document. When the service first offers it,
        // reload the connected route on its existing surface. Keep teardown for capture and fullscreen.
        if (reconciling && !explicitReload && !explicitNavigate && phase == RendererPhase.CONNECTED &&
            dashboardNativeAssist == false && causes.singleOrNull() == RendererRebuildCause.NATIVE_ASSIST &&
            pageMicrophoneOwner == null && customView == null
        ) {
            dashboardNativeAssist = true
            pacer.reload("native Assist available")
            return
        }
        Log.i(TAG, "renderer no longer embodies its configuration (${causes.joinToString { it.name.lowercase() }}) — rebuilding")
        val superseded = BuiltinDashboard.consumeSupersededReload()
        when {
            RendererRebuildCause.ROUTE in causes || RendererRebuildCause.ENDPOINT in causes ->
                statusScreens.announceDeliberateRestart(RECONNECT_RELOAD_REASON)
            RendererRebuildCause.ENTITY_FILTER in causes -> statusScreens.announceDeliberateRestart(
                getString(R.string.optimizing_entities_restart),
                learning = superseded == BuiltinDashboard.LEARNING_RELOAD_REASON,
            )
            // The fresh theme script runs the hand-back transaction before Home Assistant's own bootstrap
            // reads the store, so the restored value is the one the frontend boots with.
            RendererRebuildCause.THEME in causes || RendererRebuildCause.THEME_POLICY in causes ->
                statusScreens.announceDeliberateRestart(getString(R.string.applying_dashboard_theme))
        }
        if (causes.any { it.readmit }) {
            compatibilityJob?.cancel()
            compatibilityCheckingOwner = null
            compatibilityReadyUrl = null
            compatibilityAttempts.invalidate()
        }
        if (causes.any { it.resolveHome }) invalidateHomeDashboardResolution()
        if (explicitReload || explicitNavigate || causes.any { it.consent }) consentToRetry(causes.first().name.lowercase())
        // The credential this rebuild re-admits with is the one the renderer now answers for, built or not:
        // a refused re-admission otherwise re-fired the change on every later trigger, replaying the
        // refused credential to Home Assistant over the status screen.
        if (RendererRebuildCause.CREDENTIAL in causes) builtAuthOwner = config.haAuthSnapshot().stableOwner()
        // The on-panel sign-in ends here, not in its page's success callback: committing the credential relaunches
        // this renderer, and the rebuild tears the sign-in page down before that callback can run (bench Shelly
        // X2i, 2026-11-11). A setup question still open then takes the panel straight back to its wizard.
        if (RendererRebuildCause.SIGNED_IN in causes) SetupWizardResume.arm()
        if (phase == RendererPhase.CONNECTED && loadingScreen == null) holdDashboardFrame()
        teardownWeb()
        entityGate.configureEntityFilter(config, prepared)
        buildAndLoad(config)
    }

    // --- frontend-handshake watchdog + reconnect ---

    /** The pacer's view of this activity, read at call time. A factory, so a JVM test builds the same one. */
    private fun createPacer(): DashboardRendererPacer = DashboardRendererPacer(main, object : DashboardRendererPacer.Host {
        override val destroyed get() = this@DashboardActivity.destroyed
        override val owned get() = BuiltinDashboard.ownsActivity(activityOwner)
        override val phase get() = this@DashboardActivity.phase
        override val web get() = this@DashboardActivity.web
        override val signInShown get() = signInShownForUrl != null
        override val rendererGeneration get() = this@DashboardActivity.rendererGeneration
        override fun rendererCurrent(generation: Long, view: DashboardSurface): Boolean = this@DashboardActivity.rendererCurrent(generation, view)
        override fun loadStarting() {
            val shown = phase == RendererPhase.CONNECTED && loadingScreen == null
            on(RendererEvent.LOAD_STARTED)
            if (phase == RendererPhase.LOADING) coverLoad(shown)
            embodiment.loadStarted(rendererValues { it == RendererApply.RELOAD })
            clearedThisLoad = false
        }
        override fun screenChanged(awake: Boolean) {
            entityGate.onScreenChanged(awake)
            webCover.screenChanged(awake)
            statusScreens.screenChanged(awake)
            (loadingScreen ?: root as? DashboardLoadingScreen)?.screenChanged(awake)
        }
        override fun woke() { lastTouchAt = SystemClock.elapsedRealtime() }
        override fun handshakeTimedOut(): Boolean = bridge.handshakeTimedOut()
        override fun blockHandshakeMissed() {
            showDashboardBlocked(
                getString(R.string.home_assistant_unresponsive),
                getString(R.string.home_assistant_unresponsive_detail),
                AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED,
            )
        }
        override fun recoveryStarting() { statusScreens.announceDeliberateRestart(RECONNECT_RELOAD_REASON) }
        override fun escalate(step: HandshakeRecoveryStep) { escalateHandshakeRecovery(step) }
        override fun reloadTarget(): Boolean = this@DashboardActivity.reloadTarget()
    })

    /**
     * A reload has already failed [DashboardRetryPolicy.consecutiveMisses] times in a row, so do more
     * than reload. [HandshakeRecoveryStep.FRESH_LOAD] loads the dashboard target afresh into the held
     * WebView (a new bus and auth document, never `reload()`) and re-runs the authenticated dashboard
     * resolution behind it, which corrects the page if the answer changed. [HandshakeRecoveryStep.RECREATE_WEBVIEW]
     * replaces the WebView as well, through the same teardown and build a settings change uses. Neither
     * touches the crash budget or relaunches anything: the renderer crash path stays the only owner of
     * both.
     */
    private fun escalateHandshakeRecovery(step: HandshakeRecoveryStep) {
        val misses = pacer.retryPolicy.consecutiveMisses
        if (step == HandshakeRecoveryStep.FRESH_LOAD) {
            Log.w(
                TAG,
                "frontend handshake missed $misses times in a row — escalating: fresh dashboard resolution " +
                    "and load, then WebView recreation, with backoff",
            )
        }
        val config = activityConfig
        // The resolution the page is showing, if it still belongs to the current credential and path. It
        // goes back to provisional, so the resolution below refreshes it live instead of reusing it.
        val resolved = homeDashboardResolution
            ?.takeIf { it.owner == homeDashboardOwner(config) && it.resolution.path != null }
        val recreate = step == HandshakeRecoveryStep.RECREATE_WEBVIEW || resolved == null || web == null
        Log.w(
            TAG,
            "frontend handshake watchdog fired (miss $misses) — " +
                if (recreate) "recreating the dashboard WebView" else "fresh dashboard load",
        )
        // Same reason as the reload: this load now owns recovery.
        pacer.wakeMediaRecovery.invalidate()
        resolved?.let { homeDashboardResolution = it.copy(confirmed = false) }
        if (recreate) {
            teardownWeb()
            buildAndLoad(config)
        } else {
            loadCorrectedHomeDashboard()
            // A failed bus rotation already replaced the page with a blocked screen; resolving now would
            // build a renderer over it.
            if (web != null) {
                provisionalHomeDashboardEpoch = dashboardNavigationEpoch
                resolveHomeDashboardAndLoad(config)
            }
        }
        // No renderer means a native screen took over and owns its own recovery.
        if (web == null) return
        BuiltinDashboard.recordRendererReload(SystemClock.elapsedRealtime()) // involuntary: handshake stalled
        // The new load armed the cold-start window; keep it no shorter than the reload it replaced.
        pacer.armWatchdog(maxOf(DashboardRendererPacer.INITIAL_HANDSHAKE_MS, pacer.retryPolicy.afterRetry()))
    }

    /** Fired from the external-bus `connection-status` message: the frontend telling us it connected or
     *  dropped its websocket. Posted onto the main thread, so it can race onDestroy — guard on [destroyed]. */
    private fun onConnectionStatus(
        event: ExternalBusProtocol.ConnectionEvent,
        generation: Long,
        session: ExternalBusController.Session,
    ) {
        if (!bridge.current(generation, session)) return
        if (event == ExternalBusProtocol.ConnectionEvent.CONNECTED) {
            on(RendererEvent.CONNECTED)
            loadingScreen?.connected()
            embodiment.connected()
            publishPendingSettings()
            activityConfig.synchronizedTransaction {
                if (!bridge.current(generation, session)) return@synchronizedTransaction
                // The page's own route, current here under the configuration lock: setup's proof belongs to it.
                BuiltinDashboard.recordConnected(SystemClock.elapsedRealtime(), rendererRoute?.epoch ?: BuiltinDashboard.NO_ROUTE_EPOCH) // TTI: load-start → interactive
                // A subsequent unfinished setup journey is a repair once the panel has rendered.
                if (!activityConfig.setupEverCompleted) activityConfig.recordBuiltinSetupCompletion()
            }
            statusScreens.clearReloadNotice()
            authInvalids = 0; refreshRejects = 0 // auth demonstrably works
            pacer.onConnected(generation)
            if (!clearedThisLoad) {
                // Drop the auth/redirect history entries so Back can't reach a stale login page, and
                // persist cookies so an unclean process death right after login doesn't lose the session.
                web?.clearHistory(); clearedThisLoad = true
                runCatching { CookieManager.getInstance().flush() }
            }
            captureDashboardTheme(generation, session)
            Log.i(TAG, "frontend connected")
            bridge.connected(session)
        } else {
            val wasConnected = frontendConnected
            on(RendererEvent.DISCONNECTED)
            // auth-invalid is the frontend saying HA refused its token. One can be a race around a token
            // refresh; several in a row mean the credential is dead — latch instead of reload-looping.
            if (event == ExternalBusProtocol.ConnectionEvent.AUTH_INVALID && ++authInvalids >= AUTH_INVALID_LATCH) {
                latchAuthFailure("repeated auth-invalid")
                return
            }
            bridge.disconnected(session)
            pacer.onDisconnected(wasConnected, event.wireValue)
        }
    }

    /** Remember HA's own per-device theme so the native pre-WebView launch screen matches it on the
     * next boot, and publish the scheme the frontend is ACTUALLY rendering so `/api/v1/status` can say
     * when an explicit Home Assistant theme is overriding this panel's Dashboard theme. The JS returns
     * only booleans/null in a fixed two-letter shape, avoiding any localStorage contents in logs. */
    private fun captureDashboardTheme(
        generation: Long,
        session: ExternalBusController.Session,
    ) {
        if (!bridge.current(generation, session)) return
        // Theme-update events can arrive faster than WebView callbacks. Only the newest read from the
        // current connection may publish, so an older answer cannot overwrite a later HA choice.
        val observationEpoch = ++themeObservationEpoch
        web?.evaluate(ExternalAuthProtocol.THEME_OBSERVATION_JS) { result ->
            if (!bridge.current(generation, session) || !frontendConnected ||
                observationEpoch != themeObservationEpoch
            ) return@evaluate
            val observed = ExternalAuthProtocol.parseThemeObservation(result)
            when (observed.storedDark) {
                true -> activityConfig.setDashboardThemeDark(true)
                false -> activityConfig.setDashboardThemeDark(false)
                // An explicit absence is an observation too. Recording only true/false made the key
                // write-only, so a stored theme that later went away (or a forced one this panel just
                // handed back) kept outranking the system setting on every native screen.
                null -> if (observed.valid) activityConfig.clearDashboardThemeDark()
            }
            RendererAdmissionRuntime.setEffectiveTheme(activityOwner, observed.effectiveDark)
        }
    }

    /** The token refresher got a terminal rejection from HA. One could be a freak intermediary event;
     *  two consecutive responses mean the unchanged login settings cannot recover — latch. */
    private fun onAuthRejected(generation: Long) {
        if (!rendererCurrent(generation) || authLatched) return
        if (++refreshRejects >= REFRESH_REJECT_LATCH) latchAuthFailure("login settings rejected by HA")
    }

    /** Stop the retry machinery and show a clear on-panel message naming the fix — a panel retrying a
     *  rejected login settings forever is churn with no exit, and a silent blank is a never-blank violation.
     *  The `:8888` health warnings surface the same state off-panel via [BuiltinDashboard.authLatched]. */
    private fun latchAuthFailure(why: String) {
        if (authLatched) return
        on(RendererEvent.LOGIN_REFUSED)
        renderAuthLatchPage()
        Log.e(TAG, "auth latched ($why) — showing fix instructions, no further retries until reload/reconfig")
    }

    /**
     * Draw the terminal sign-in page, separately from latching.
     *
     * Latching is one-way and guards its own re-entry, so a theme change could not redraw this page
     * through it — the guard returned before any drawing happened and the page kept the palette and
     * artwork it was first built with.
     */
    private fun renderAuthLatchPage() {
        if (!authLatched) return
        pacer.disarmWatchdog()
        web?.let(bridge::suspend)
        // Panel Assistant's own screen, and for the sharpest reason on any of them: the line names Home
        // Assistant, the browser behind it normally shows Home Assistant, and the decision being reported —
        // stop retrying — is entirely the panel's.
        blankWebDocument()
        val phoneUrl = configureQrPath(AdmissionOutcome.CREDENTIAL_REFUSED)?.let { path ->
            statusScreens.provenSignInUrl(path) { if (authLatched) renderAuthLatchPage() }
        }
        showWebCover { cover ->
            val notice = cover.notice
            val configure = if (phoneUrl == null) notice.actions(
                notice.action(getString(R.string.configure)) {
                    startActivity(Intent(this, ConfigActivity::class.java).putExtra("path", "/configure"))
                },
            ) else null
            cover.setBody(
                getString(R.string.notice_pill_action_needed),
                phoneUrl?.let { notice.qr(it, getString(R.string.config_qr_description, it), getString(R.string.notice_qr_sign_in_again)) },
                notice.line(getString(R.string.sign_in_rejected_title)),
                notice.footer(getString(R.string.sign_in_rejected_terminal_detail)),
                configure,
                // The fix names the address, so it is offered only with the address it names.
                phoneUrl?.let { notice.footer(getString(R.string.sign_in_rejected_fix, it.substringBefore('#'))) },
            )
        }
    }

    /**
     * Replace whatever the WebView was drawing with an empty page in the panel's background, so neither a
     * stale dashboard nor Android's grey error page sits behind the cover or shows through a rebuild.
     */
    private fun blankWebDocument() {
        val background = statusPalette(reconnectSurfaceDark()).background
        web?.showHtml("<!doctype html><html><body style=\"background:$background;margin:0\"></body></html>")
    }

    /** A navigate, an explicit reload or a configuration change: consent to try again. It restarts the
     *  handshake cadence and clears a refused login or a reconnecting page; the caller then loads or rebuilds. */
    private fun consentToRetry(why: String) {
        authInvalids = 0; refreshRejects = 0
        pacer.retryPolicy.reset()
        if (authLatched) {
            // A latched page runs no automatic retry, so reaching here is a deliberate reload or change:
            // that consent also lets the shared credential authority ask Home Assistant once more.
            HaCredentialManager.forgetRefusal()
            Log.i(TAG, "auth latch cleared ($why)")
        }
        on(RendererEvent.CONSENT)
    }

    private fun onNetworkAvailable() {
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner) || authLatched) return
        // Ignore only the registration callback when the activity started online. If it started without
        // a default network, its first onAvailable is the boot-time Wi-Fi arrival and must recover now.
        if (networkRecovery?.onAvailable() != true) return
        // Not gated on this activity being stopped: a network that arrives between the tap and onPause must
        // still bring the dashboard back over the settings page about to open.
        if (statusScreens.networkSettingsOpen) {
            // Joined from the waiting screen's network settings: come back over them, since a panel with
            // its navigation bar turned off has no Back to leave them by.
            statusScreens.networkSettingsClosed()
            Log.i(TAG, "network arrived while network settings were open — returning to the dashboard")
            runCatching {
                startActivity(Intent(this, DashboardActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }.onFailure { Log.w(TAG, "could not return to the dashboard over network settings", it) }
        }
        if (signInShownForUrl != null) {
            // The physical sign-in view has no V2 bus document or handshake. Let its ordinary browser
            // connection recover; routing it through dashboard reload/watchdog machinery can erase a
            // partially typed password and can never satisfy the dashboard handshake.
            Log.i(TAG, "network regained during on-panel sign-in — leaving the live sign-in page intact")
            return
        }
        if (web == null) {
            // No WebView is also what a blocked admission screen leaves. One that only a person can clear
            // keeps its Retry: building again here would put a refused login to Home Assistant once per flap.
            val blocked = ownAdmission()?.record?.takeIf { it.state == RendererAdmissionState.BLOCKED }?.outcome
            if (blocked != null && admissionRetryClass(blocked) == AdmissionRetryClass.MANUAL_ONLY) {
                Log.i(TAG, "network regained over a blocked admission screen (${blocked.name.lowercase()}) — leaving it for its Retry")
                return
            }
            val waitMs = statusScreens.endNetworkWait()
            Log.i(TAG, "network became available during startup after ${waitMs}ms — creating dashboard WebView")
            pacer.retryPolicy.reset()
            if (homeDashboardCheckingOwner != null) {
                invalidateHomeDashboardResolution(resetRetry = false)
            }
            buildAndLoad(activityConfig)
            if (!pacer.screenAwake) pacer.scheduleDarkSettle()
            return
        }
        if (frontendConnected || !pacer.screenAwake) return // frozen page reconnects itself on wake
        if (phase != RendererPhase.RECONNECTING) {
            // A route returning is not HA's websocket reconnecting. Keep the live document and its
            // existing watchdog deadline while the frontend retries its own connection in place.
            Log.i(TAG, "network regained — keeping dashboard for frontend reconnect")
            return
        }
        // A failed main-frame load left a local reconnecting document, not a live HA page.
        statusScreens.announceDeliberateRestart(RECONNECT_RELOAD_REASON)
        pacer.reload("network regained over broken page")
    }

    private fun onTopPull() {
        topPullRefreshed(
            gestureAction(PanelGestures.EDGE_TOP),
            reload = { pacer.reload("pull-to-refresh") },
            stopSpinner = { swipe?.isRefreshing = false },
            dispatch = ::dispatchGesture,
        )
    }

    private fun gestureAction(trigger: String): String = PanelGestureRuntime.action(activityConfig, trigger)

    /** A recognised dashboard gesture. Gestures act only while the screen is on. */
    private fun dispatchGesture(trigger: String, action: String) {
        if (pacer.screenAwake) PanelGestureRuntime.dispatch(trigger, action)
    }

    /** This dashboard's own gesture primitives, run on the main thread whichever thread asks. */
    private val gesturePage = object : PanelGestureDispatcher.Page {
        override fun back() { main.post { if (!destroyed) goBackInHistory() } }
        override fun defaultDashboard() { main.post { gestureNavigate(resolvedHomeDashboard(activityConfig)) } }
        override fun reload() { main.post { if (!destroyed) pacer.reload("gesture") } }
        override fun dashboard(urlPath: String) { main.post { gestureNavigate(urlPath) } }
        override fun settings() {
            main.post {
                if (!destroyed) startActivity(Intent(this@DashboardActivity, ConfigActivity::class.java).putExtra("path", "/configure"))
            }
        }
        override fun view(step: Int) {
            main.post {
                val w = web?.takeIf { !destroyed && frontendConnected && rendererCurrent(rendererGeneration, it) }
                if (w == null) {
                    Log.i(TAG, "gesture view skipped — the frontend is not connected")
                    return@post
                }
                w.evaluate(io.panelassistant.android.gesture.DashboardViews.READ_JS) { raw ->
                    val read = raw?.takeIf { it != "null" }?.let { runCatching { org.json.JSONArray("[$it]").getString(0) }.getOrNull() }
                    val target = io.panelassistant.android.gesture.DashboardViews.step(read, step)
                    if (target == null) Log.i(TAG, "gesture view skipped — no other view on this dashboard")
                    else gestureNavigate(target)
                }
            }
        }
    }

    /** A gesture's dashboard: a frontend navigate that adds history, as a Home Assistant navigate does. */
    private fun gestureNavigate(path: String?) {
        if (destroyed) return
        if (path == null || web == null || !frontendConnected) {
            Log.i(TAG, "gesture navigation skipped — ${if (path == null) "the home dashboard is not resolved" else "the frontend is not connected"}")
            return
        }
        sendBusNavigate(path, replace = false)
    }

    /** A voice Back: the previous page in this WebView's history, false when there is none. */
    private fun goBackInHistory(): Boolean {
        val w = web?.takeIf { rendererCurrent(rendererGeneration, it) } ?: return false
        val history = w.history()
        val urls = history.urls
        val steps = BuiltinDashboard.previousPageSteps(urls, history.currentIndex) ?: return false
        noteDeliberateDashboardNavigation()
        idleReturnLatch.otherNavigation()
        // From the page, not goBackOrForward: Chromium skips history entries a page added without a
        // user gesture when the embedder goes back, which is every entry a Home Assistant navigate adds.
        w.evaluate("history.go(-$steps)", null)
        return true
    }

    private fun <T> onMain(block: () -> T): T? = BuiltinDashboard.callWithin({ main.post(it) }, 2_000) {
        runCatching(block).onFailure { Log.w(TAG, "main-thread dashboard operation failed", it) }.getOrNull()
    }

    private fun onBusNavigateCompleted(path: String, success: Boolean) = idleReturnLatch.completed(path, success)

    private fun onPageHistory(url: String) = idleReturnLatch.pageAt(url)

    /** Like every chosen navigation ([sendBusNavigate]), a notification card's link ends an idle return's hold. */
    private fun onBridgeNavigateChosen() = idleReturnLatch.otherNavigation()

    private fun sendBusNavigate(path: String, replace: Boolean = true, idleReturn: Boolean = false) {
        if (!idleReturn) idleReturnLatch.otherNavigation()
        noteDeliberateDashboardNavigation(path)
        noteAppNavigationTarget(path)
        bridge.navigate(path, replace)
    }

    /** Every navigation that CHOOSES a target — bus navigates (user, Home Assistant, idle return, correction),
     *  full loads of a chosen URL, and navigation observed inside the frontend itself — bumps this.
     *  Mechanical reloads of the same target do not, and neither does going to [target] while it is the
     *  provisional home the pending correction will replace (an idle return or reload right after a home
     *  dashboard change): that chooses nothing new. The async cache correction compares against it
     *  so it can never overwrite a navigation that arrived after the provisional page was chosen. */
    private fun noteDeliberateDashboardNavigation(target: String? = null) {
        val provisional = homeDashboardResolution?.takeIf { !it.confirmed && provisionalHomeDashboardEpoch != null }
            ?.resolution?.path
        if (target != null && provisional != null && normalizeDashboardTarget(target) == normalizeDashboardTarget(provisional)) return
        dashboardNavigationEpoch++
    }

    /** Record what the app itself last aimed the page at, so frontend-observed navigation to the
     *  SAME dashboard (our own load echoing back, or a redirect within it) is not mistaken for the
     *  user going somewhere else. */
    private fun noteAppNavigationTarget(path: String) {
        appNavigatedDashboardRoute = path
    }

    /** True when a frontend-observed location names a different dashboard from the one the app last
     *  aimed at — i.e. genuine user/SPA navigation away from it. An unparseable or same-root
     *  location is deliberately NOT treated as foreign: over-counting would cancel legitimate
     *  corrections, and the correction is a convenience while being pulled off a page is not. */
    private fun observedDashboardNavigationIsForeign(url: String): Boolean {
        val observed = runCatching { android.net.Uri.parse(url).path }.getOrNull() ?: return false
        val claimed = appNavigatedDashboardRoute ?: return false
        // Once the frontend has connected, the page belongs to the user: ANY route change is their
        // choice, including a view change inside the same dashboard (/alpha -> /alpha/view-2),
        // which a root-only comparison silently allowed a delayed correction to overrule. Before the
        // first connection the page is still OUR load settling — the frontend normalising to a
        // default view, or a server redirect — so only a different dashboard root counts, otherwise
        // every launch would cancel its own correction.
        val foreign = if (frontendConnected) {
            HomeDashboardLaunchCache.sameDashboardRoute(observed, claimed).not()
        } else {
            io.panelassistant.android.util.DashboardPath.let { it.firstSegment(observed) != it.firstSegment(claimed) }
        }
        if (foreign) appNavigatedDashboardRoute = observed
        return foreign
    }

    /** Idle return-to-home (opt-in): after the configured minutes with no touch, swap the frontend back
     *  to the home dashboard — a bus navigate with replace, so it's instant and keeps history flat. */
    private fun onIdleCheck() {
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        main.postDelayed(idleCheck, IDLE_CHECK_MS)
        if (!pacer.screenAwake || !frontendConnected || authLatched) return
        val config = activityConfig
        val minutes = config.dashboardIdleReturnMin
        val current = runCatching { android.net.Uri.parse(web?.getUrl()) }.getOrNull()
        val tick = DashboardIdleReturnPolicy.tick(
            minutes = minutes,
            idleMs = SystemClock.elapsedRealtime() - lastTouchAt,
            homeDashboard = { resolvedHomeDashboard(config) },
        ) { home ->
            DashboardIdleReturnPolicy.target(
                currentPath = current?.path.orEmpty(),
                currentQuery = current?.encodedQuery,
                currentFragment = current?.fragment,
                homeDashboard = home,
            )
        }
        if (idleUnresolvedNotice.shouldLog(tick)) {
            Log.w(TAG, "idle ${minutes}min — home dashboard not resolved yet; idle return waits for it")
        }
        if (tick !is DashboardIdleReturnPolicy.Tick.Return || !idleReturnLatch.admit(tick, web?.getUrl().orEmpty())) return
        Log.i(TAG, "idle ${minutes}min — returning to home dashboard (/${tick.target})")
        sendBusNavigate(tick.target, idleReturn = true)
    }

    /** Register once and return whether Android already has a default network. When false, onCreate
     *  holds the WebView back entirely: loading HA's cached shell while offline only exposes HA's own
     *  long connection-failed countdown on top of Chromium's main-frame failure. */
    private fun registerNetworkCallback(): Boolean {
        conn = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val initiallyAvailable = conn?.activeNetwork != null
        networkRecovery = NetworkRecoveryGate(initiallyAvailable)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { runOnUiThread { onNetworkAvailable() } }
            override fun onLost(network: Network) { runOnUiThread {
                networkRecovery?.onLost()
            } }
        }
        netCallback = cb
        // One default-network callback for the activity's lifetime (unregistered in onDestroy) — never a
        // per-load registration, which would hit Android's per-app callback limit on a forever process.
        val registered = runCatching {
            val manager = conn ?: error("ConnectivityManager unavailable")
            manager.registerDefaultNetworkCallback(cb)
        }.onFailure { Log.w(TAG, "network callback register failed: ${it.message}") }.isSuccess
        // Never strand on the waiting screen if this OEM cannot register the callback: fall back to the
        // existing WebView watchdog path, which can still recover by polling loads.
        return initiallyAvailable || !registered
    }

    /** Re-load the dashboard: a plain reload normally, but a fresh loadUrl of the real dashboard when
     *  the WebView is currently showing the "Reconnecting…" interstitial (reloading THAT would just
     *  re-show the interstitial forever). */
    private fun reloadTarget(): Boolean {
        val w = web ?: return false
        val config = activityConfig
        val fresh = shownPage.needsFreshLoad(config.haEffectiveUrl, interstitialShown, dashboardRenderer = signInShownForUrl == null)
        // Only a fresh load needs the home dashboard; unresolved, admission loads it instead.
        val home = if (fresh) {
            resolvedHomeDashboard(config) ?: run {
                readmitForHomeDashboard("reload over the reconnecting page")
                return false
            }
        } else null
        if (!rotateBusDocument(w, config, rendererGeneration)) return false
        if (home != null) {
            val target = currentUrl(config, home)
            bridge.expectPageStart(target)
            w.loadUrl(target)
        } else {
            w.getUrl()?.let(bridge::expectPageStart)
            w.reload()
        }
        return true
    }

    /** A main-frame load failed (HA down / network out / DNS): replace Android's native gray error page
     *  with a branded dark "reconnecting" screen while the handshake watchdog keeps retrying behind it.
     *  The native error page can't be styled or suppressed any other way, and a wall panel showing
     *  `net::ERR_CONNECTION_REFUSED` between retries reads as broken rather than waiting. */
    /** Draw the reconnect page again, e.g. after a theme change while it is the visible surface. */
    private fun reissueReconnecting() {
        // Redrawing is not a new outage: the time unreachable carries on from where it was.
        if (interstitialShown) drawReconnecting(lastInterstitialDetail)
    }

    private fun showReconnecting(detail: String) {
        if (destroyed || phase.after(RendererEvent.MAIN_FRAME_FAILED) != RendererPhase.RECONNECTING || interstitialShown) return
        on(RendererEvent.MAIN_FRAME_FAILED)
        Log.w(TAG, "main-frame load error ($detail) — showing reconnecting page")
        pacer.onMainFrameFailed()
        drawReconnecting(detail)
    }

    private fun drawReconnecting(detail: String) {
        statusScreens.clearReloadNotice() // the reconnecting screen says it better
        lastInterstitialDetail = detail
        web?.let(bridge::suspend)
        // Whatever was on screen is being replaced by a page that is not Home Assistant; until this one is
        // drawn and reported, a retry must not trust an earlier Home Assistant page as the one showing.
        shownPage.forget()
        blankWebDocument()
        if (reconnectingSinceMs == 0L) reconnectingSinceMs = SystemClock.elapsedRealtime()
        showWebCover { cover ->
            val notice = cover.notice
            val hero = notice.hero("")
            webCover.countUp(hero, reconnectingSinceMs)
            cover.setBody(
                getString(R.string.notice_pill_reconnecting),
                hero,
                notice.line(getString(R.string.dashboard_reconnecting)),
                notice.footer(getString(R.string.dashboard_unreachable_retry, pacer.retryPolicy.initialRetryMs / 1_000L, pacer.retryPolicy.maxRetryMs / 1_000L)),
                notice.footer(detail, small = true),
            )
        }
    }

    /** The URL to show: a pending navigate path (consumed — one-shot, so crash rebuilds and
     *  interstitial recoveries return to home rather than replaying a stale navigate), else the
     *  resolved [home] dashboard. */
    private fun currentUrl(config: Config, home: String): String = ExternalAuthProtocol.dashboardUrl(
        config.haEffectiveUrl,
        BuiltinDashboard.consumeNavPath() ?: home,
    )

    private fun resolvedHomeDashboard(config: Config): String? =
        ownedHomeDashboardPath(homeDashboardResolution, homeDashboardOwner(config))

    /** A load of the home dashboard was asked for while none is resolved for the current owner: hand the
     *  panel back to admission, which resolves it (launch cache first, then live) and loads home itself.
     *  The same teardown-and-rebuild an authority change takes. */
    private fun readmitForHomeDashboard(why: String) {
        Log.i(TAG, "$why before the home dashboard resolved — re-entering admission")
        teardownWeb()
        buildAndLoad(activityConfig)
    }

    // Publish foreground state so SystemController.dashboardState can drive the watchdog + kiosk
    // return-loop from an in-process signal instead of a root pidof/dumpsys probe.
    //
    // The precise signal is TOP-RESUMED, not focus or resume/pause. On some OEM launchers (verified on
    // rk3576/Android-14 quickstep) opening Overview/Recents leaves the dashboard both window-FOCUSED and
    // RESUMED behind a translucent overlay — so onPause and onWindowFocusChanged never fire — yet the
    // dashboard is no longer the top activity the user is on. onTopResumedActivityChanged (API 29+) is
    // the lifecycle form of dumpsys `topResumedActivity` and flips exactly on that transition.
    // onResume/onPause are the API<29 baseline (older panels lack the callback; their launchers also
    // predate translucent Overview, so resume/pause suffices there).
    override fun onResume() {
        super.onResume()
        if (maintenanceFence.stop(this)) return
        statusScreens.networkSettingsClosed()
        if (resumeOwnsAdmissionVisibility(android.os.Build.VERSION.SDK_INT)) dashboardIsTopResumed = true
        if (!::activityConfig.isInitialized) return
        NativeLocale.apply(activityConfig.uiLanguage)
        // Below API 29 onTopResumedActivityChanged is never delivered, so resume owns visibility there.
        if (resumeOwnsAdmissionVisibility(android.os.Build.VERSION.SDK_INT)) onAdmissionVisibilityChanged(true)
        BuiltinDashboard.setActivityForeground(activityOwner, dashboardIsTopResumed)
        showVoiceOverlays()
        if (::activityConfig.isInitialized) applyRendererScreenPolicy()
        applyFullscreen()
        applyZoom()
        // Reconcile the outage card with the canonical clock on wake: `postDelayed` runs on uptime,
        // which pauses through deep sleep while the canonical window does not, so a recovery notice
        // that lapsed during sleep would otherwise stay visible until its stalled timer caught up.
        redrawLifecycleBar()
    }

    /** Camera trial: request CAMERA only when [Config.cameraEnabled] is already on and the
     *  permission is not already held. Called both from the settings-change listener above (the switch
     *  flips while this activity is resumed) and from [onResume] (the switch flipped while backgrounded). */
    private fun requestCameraPermissionIfNeeded() {
        // Camera trial: whether to ask is the session owner's decision — it alone knows the profile
        // declares a camera, the switch is on and the permission is missing — and a denial is remembered
        // durably. Reaching here means the delivery gate has seen the lifecycle's ON_RESUME, so the
        // dialog can be raised; a guard on the lifecycle state here would reject a signal that lands
        // during onResume itself and never retry it.
        if (!io.panelassistant.android.camera.CameraPermissionPrompt.shouldAsk()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return
        io.panelassistant.android.camera.CameraPermissionPrompt.asking()
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA_PERMISSION) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        io.panelassistant.android.camera.CameraPermissionPrompt.answered(granted)
        Log.d(TAG, "camera permission ${if (granted) "granted" else "denied"}")
    }

    /** The foreground built-in renderer owns its timeout policy directly (see [RendererScreenHold]). */
    private fun applyRendererScreenPolicy() = rendererScreenHold.apply()

    /** In-app PixelCopy window snapshot (API 26+) for rootless panels without API 30+ accessibility capture. */
    private fun captureWindowSnapshotPng(timeoutMs: Long): ByteArray? =
        io.panelassistant.android.platform.captureActivityWindowPng(
            activity = this,
            timeoutMs = timeoutMs,
            maxBytes = 32L * 1024 * 1024,
            main = main,
            isEligibleOnMain = {
                !destroyed && !isFinishing && !isDestroyed && dashboardIsTopResumed &&
                    BuiltinDashboard.ownsActivity(activityOwner)
            },
        )

    /** Page zoom (%). Re-read + applied on resume so a live `dashboard_zoom` change lands; the POST
     *  path also reloads the page, since a fresh load is where the initial scale reliably takes effect. */
    private fun applyZoom() {
        web?.setInitialScale((resources.displayMetrics.density * activityConfig.dashboardZoom).toInt())
    }

    /**
     * The dashboard can start before the service resolves the panel's profile, so any page it has when the
     * profile's zoom default arrives was built at the old default. Watched from before the first page is
     * built: a page built later reads the new default itself.
     */
    private fun watchProfileZoom() {
        profileZoomChanges = ServiceProfileZoom.onPublish { previous, next ->
            if (previous != next) activityScope.launch { onProfileZoomDefaultChanged() }
        }
    }

    /** Reload at the new default, as a Configure zoom change does: a fresh load is where the scale takes effect. */
    private fun onProfileZoomDefaultChanged() {
        // The on-panel sign-in is no dashboard page: a reload would erase a partly typed password, and the
        // dashboard it opens next is built at the new default. An owner's zoom ignores the default.
        if (destroyed || web == null || signInShownForUrl != null || activityConfig.dashboardZoomStored) return
        applyZoom()
        // Only the owner's dashboard reloads, as on network regain. A refused login keeps its WebView behind the
        // latch page, and its next load is a consented one at the scale just set; a superseded Activity never shows.
        if (!BuiltinDashboard.ownsActivity(activityOwner) || authLatched) return
        pacer.reload("dashboard zoom default from the panel profile")
    }

    /**
     * Edge-to-edge dashboard (issue #25): hide the Android status + navigation bars while the dashboard is
     * up. BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE keeps the admin escape — a swipe from a screen edge
     * reveals the bars briefly — so this can never strand anyone. Now that the dashboard is our own
     * activity this is plain app-level immersive (no root, unlike suppressing bars for a foreign
     * renderer). Re-asserted on resume and on regaining window focus, because the system restores bars
     * after transient reveals and some dialogs. Toggle: Configure → Built-in renderer → "Hide Android system bars".
     */
    private fun applyFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (activityConfig.dashboardFullscreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (maintenanceFence.stop(this)) return
        if (hasFocus && ::activityConfig.isInitialized) applyFullscreen()
    }
    override fun onPause() {
        io.panelassistant.android.assist.VoiceOverlays.hide()
        dashboardIsTopResumed = false
        onAdmissionVisibilityChanged(false)            // the retry stays armed; only the repaint stops
        BuiltinDashboard.setActivityForeground(activityOwner, false)
        super.onPause()
    }
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (maintenanceFence.stop(this)) return
        dashboardIsTopResumed = isTopResumedActivity
        if (!resumeOwnsAdmissionVisibility(android.os.Build.VERSION.SDK_INT)) {
            onAdmissionVisibilityChanged(isTopResumedActivity)
        }
        BuiltinDashboard.setActivityForeground(activityOwner, isTopResumedActivity)
    }

    /** configChanges declares uiMode, so a system dark/light flip lands here instead of recreating the
     *  activity — re-mirror it into the 10..12 force-dark flag (the frontend re-themes live off the
     *  resulting prefers-color-scheme change; no reload). No-op below 10 (config-driven) and on 13+. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (maintenanceFence.stop(this)) return
        if (android.os.Build.VERSION.SDK_INT in 29..32) web?.asWebView?.let { applyDashboardForceDark(it) }
        if (!::activityConfig.isInitialized) return
        statusScreens.onConfigurationChanged()
    }

    /** The detail last shown on the reconnect page, so a theme change can redraw it unchanged. */
    private var lastInterstitialDetail: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildAndLoad(config: Config) {
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        // Sign-in is checked FIRST, ahead of the entity-bootstrap hold. The hold derives only from the
        // learning/filter flags, so on a panel with entity learning enabled and no credential yet it is
        // entered unconditionally and never left — the bootstrap it waits for needs an authenticated
        // Home Assistant connection that only the sign-in below can produce. Ordered the other way this
        // is a second, quieter deadlock sitting directly behind the readiness gate.
        val url = config.haEffectiveUrl.trim().trimEnd('/')
        if (haSignInPending(url, config.haToken, config.haRefreshToken)) {
            showPhysicalHaSignIn(url)
            return
        }
        // Native sign-in can cover setup before the dashboard choice is saved. Reopen the
        // outstanding setup question before admitting the renderer.
        if (setupQuestionHoldsRenderer(config, url)) {
            entityGate.showWaitingForEntityFilterAnswer()
            return
        }
        if (entityGate.holdsRenderer(config)) {
            entityGate.showWaitingForEntityBootstrap()
            return
        }
        val owner = DashboardV2CompatibilityOwner(url, config.haAuthSnapshot().stableOwner(), config.haRouteEpoch())
        if (secureBridgeAdmission(DashboardEngine.features) == AdmissionOutcome.BRIDGE_UNAVAILABLE) {
            statusScreens.showBlockedAdmissionScreen(
                getString(R.string.web_viewer_too_old_title),
                getString(R.string.web_viewer_too_old_detail),
                AdmissionOutcome.BRIDGE_UNAVAILABLE,
                heroWord = getString(R.string.notice_hero_ancient_webview),
            )
            return
        }
        if (compatibilityReadyUrl == url) {
            resolveHomeDashboardAndLoad(config)
            return
        }
        if (compatibilityCheckingOwner == owner && compatibilityJob?.isActive == true) return
        compatibilityJob?.cancel()
        val compatibilityTicket = compatibilityAttempts.start(owner)
        val versionUrl = config.haUrl
        compatibilityCheckingOwner = owner
        statusScreens.showAdmissionProgressScreen(
            R.string.checking_ha_compatibility,
            R.string.notice_hero_version_check,
            R.string.notice_line_ha_compatibility,
            R.string.checking_ha_compatibility_detail,
        )
        compatibilityJob = activityScope.launch {
            val result = DashboardV2CompatibilityProbe(
                config,
                stillCurrent = {
                    !destroyed && BuiltinDashboard.ownsActivity(activityOwner) &&
                        compatibilityAttempts.owns(compatibilityTicket, compatibilityOwner(config))
                },
            ).check()
            val cachedVersion = config.fallbackHaServerVersion(result, versionUrl)
            val currentConfig = activityConfig
            val currentOwner = compatibilityOwner(currentConfig)
            if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner) ||
                !compatibilityAttempts.owns(compatibilityTicket, currentOwner)
            ) return@launch
            compatibilityCheckingOwner = null
            when (val admission = DashboardV2Admission.resolve(result, cachedVersion)) {
                is DashboardV2Admission.Compatible -> {
                    // Admitted on a cached version is recorded DISTINCTLY from a live pass. The panel
                    // starts, but nothing about the server was confirmed this time — and when the
                    // page then hits the same wall the check could not cross, the panel is admitted
                    // and blank while every other health signal it has still reads normal.
                    RendererAdmissionRuntime.record(
                        owner = activityOwner,
                        state = RendererAdmissionState.ADMITTED,
                        nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
                        admittedOnCachedVersion = !admission.live,
                        evidence = (result as? DashboardV2ProbeResult.Unavailable)?.evidence
                            ?: HaTransportEvidence.NONE,
                    )
                    if (!admission.live) {
                        val detail = (result as DashboardV2ProbeResult.Unavailable).detail
                        Log.w(TAG, "HA version check unavailable; using previously verified ${admission.version} ($detail)")
                    }
                    compatibilityReadyUrl = url
                    bridge.resetHandshake()
                    buildAndLoad(currentConfig)
                    if (admission.live) config.recordHaServerVersion(versionUrl, admission.version)
                }
                is DashboardV2Admission.Blocked -> when (val blocked = admission.result) {
                    is DashboardV2ProbeResult.UnsupportedHa -> {
                        statusScreens.showBlockedAdmissionScreen(
                            getString(R.string.ha_upgrade_required),
                            getString(R.string.ha_upgrade_required_detail, blocked.version),
                            AdmissionOutcome.UNSUPPORTED_HA,
                            heroWord = getString(R.string.notice_hero_upgrade_ha),
                        )
                        config.recordHaServerVersion(versionUrl, blocked.version)
                    }
                    // A degraded proxy or captive-portal response lands here too, so probe again at
                    // the ceiling cadence rather than never.
                    is DashboardV2ProbeResult.Unverifiable -> statusScreens.showBlockedAdmissionScreen(
                        getString(R.string.ha_version_unverifiable),
                        getString(R.string.ha_version_unverifiable_detail, blocked.version?.let { " (“$it”)" }.orEmpty()),
                        AdmissionOutcome.VERSION_UNVERIFIABLE,
                    )
                    // Two different situations, kept as separate outcomes so a diagnostic surface can
                    // tell them apart, but BOTH person-repaired. Neither runs a timer: an absent
                    // credential has nothing to re-ask with, and replaying an unchanged rejected one
                    // every few minutes is what triggers Home Assistant's login-attempt banning, which
                    // would turn a repairable refusal into a locked-out account. Only a resolution
                    // carrying no authentication verdict at all retries by itself.
                    //
                    // The copy below must therefore never promise that the panel keeps checking. It
                    // did between the ceiling-cadence proposal and the review correction that kept
                    // this outcome manual, which left the screen promising a retry that never came.
                    DashboardV2ProbeResult.AuthenticationFailed -> {
                        val neverSignedIn = config.haToken.isBlank() && config.haRefreshToken.isBlank()
                        // Nothing recorded WHY the panel reached this verdict, leaving no way to tell a
                        // refusal from a probe that ran too early.
                        Log.w(
                            TAG,
                            "HA admission refused authentication (neverSignedIn=$neverSignedIn) — " +
                                "no token was accepted for the compatibility check",
                        )
                        statusScreens.showBlockedAdmissionScreen(
                            if (neverSignedIn) {
                                getString(R.string.ha_sign_in_needed)
                            } else {
                                getString(R.string.ha_sign_in_rejected)
                            },
                            if (neverSignedIn) {
                                getString(R.string.ha_sign_in_needed_detail)
                            } else {
                                getString(R.string.ha_sign_in_rejected_detail)
                            },
                            if (neverSignedIn) {
                                AdmissionOutcome.SIGN_IN_REQUIRED
                            } else {
                                AdmissionOutcome.CREDENTIAL_REFUSED
                            },
                        )
                    }
                    is DashboardV2ProbeResult.Unavailable -> {
                        val tried = HaTriedAddress.describe(HaConnectionRoutes.current(config).url, blocked.evidence.fault)
                        // The lookup suspended: draw only if this attempt still owns the screen.
                        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner) ||
                            !compatibilityAttempts.owns(compatibilityTicket, compatibilityOwner(activityConfig))
                        ) return@launch
                        statusScreens.showBlockedAdmissionScreen(
                            getString(R.string.cannot_reach_ha),
                            statusScreens.localizedHaUnavailableDetail(blocked),
                            AdmissionOutcome.TRANSPORT_FAILED,
                            blocked.evidence,
                            // The address stands on its own line, so it needs no words and reads the same in every language.
                            line = listOfNotNull(getString(R.string.cannot_reach_ha), tried).joinToString("\n"),
                        )
                    }
                    is DashboardV2ProbeResult.Compatible -> error("compatible result cannot be blocked")
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showPhysicalHaSignIn(haUrl: String) {
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        statusScreens.cancelAdmissionAutoRetry()
        // Already showing sign-in for this exact URL: keep the live WebView. Every config save relaunches
        // this activity, and the browser form posts on each save, so rebuilding here would discard a
        // part-typed Home Assistant password whenever anything else was saved from another device.
        if (signInShownForUrl == haUrl && web != null) {
            Log.i(TAG, "on-panel sign-in already showing for this endpoint — keeping the current screen")
            return
        }
        if (web != null) teardownWeb()
        signInShownForUrl = haUrl
        on(RendererEvent.SIGN_IN_SHOWN)
        val generation = rendererGate.open()
        // One host for the whole sign-in: the start page, every restart and the callback check. The LAN address
        // names this panel on Home Assistant's sign-in page; loopback is the fallback (panelSignInHost).
        val panelHost = panelSignInHost(localIpv4())
        lateinit var signIn: PanelHaSignInClient
        signIn = PanelHaSignInClient(haUrl, activityConfig.httpPort, object : PanelHaSignInClient.Host {
            override fun isCurrent(view: DashboardSurface) = rendererCurrent(generation, view)
            override fun retryLater(view: DashboardSurface, delayMs: Long) {
                main.postDelayed({
                    if (rendererCurrent(generation, view) && !destroyed) view.loadUrl(signIn.startUrl())
                }, delayMs)
            }
            override fun showUnreachable() = statusScreens.showBlockedAdmissionScreen(
                getString(R.string.ha_sign_in_page_failed),
                getString(R.string.ha_sign_in_page_failed_detail),
                AdmissionOutcome.SIGN_IN_PAGE_UNREACHABLE,
            )
            override fun onSignedIn(view: DashboardSurface) {
                // The sign-in covered the setup wizard; if a question is still open, the dashboard's
                // setup-question screen takes the panel straight back to it rather than waiting for a tap.
                SetupWizardResume.arm()
                main.postDelayed({
                    if (rendererCurrent(generation, view)) {
                        compatibilityReadyUrl = null
                        compatibilityCheckingOwner = null
                        compatibilityAttempts.invalidate()
                        buildAndLoad(activityConfig)
                    }
                }, 750L)
            }
        }, panelHost)
        // A build with a bundled engine signs in on it too: the panel's own WebView may be too old for the page.
        val view: DashboardSurface = DashboardEngine.bundled?.createSurface(this, signIn.surfaceEvents())?.also {
            signIn.reportFrom(it)
            it.view.setBackgroundColor(BG_DARK)
        } ?: SystemDashboardSurface(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowContentAccess = false
            settings.allowFileAccess = false
            setBackgroundColor(BG_DARK)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = signIn
        }
        web = view
        val content = FrameLayout(this).apply {
            setBackgroundColor(BG_DARK)
            addView(view.view, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        }
        // The status frame's redraw belongs to the status frame. Left armed here, a later
        // configuration change replaced this live sign-in WebView with an obsolete status screen and
        // could strand the panel, because the transition that produced that screen will not repeat.
        statusScreens.clearRerender()
        root = content
        setContentView(content)
        // The sign-in starts no dashboard load, so it must unfreeze timers an activity it replaced froze itself.
        pacer.resumeTimersIfOwner(view)
        Log.i(TAG, "on-panel sign-in opened on ${if (panelHost == PANEL_SIGN_IN_LOOPBACK_HOST) "loopback" else "the LAN address"}")
        view.loadUrl(signIn.startUrl())
    }

    private fun compatibilityOwner(config: Config): DashboardV2CompatibilityOwner =
        DashboardV2CompatibilityOwner(
            normalizedUrl = config.haEffectiveUrl.trim().trimEnd('/'),
            authOwner = config.haAuthSnapshot().stableOwner(),
            routeEpoch = config.haRouteEpoch(),
        )

    private fun homeDashboardOwner(config: Config): HomeDashboardResolutionOwner =
        HomeDashboardResolutionOwner(
            authOwner = config.haAuthSnapshot().stableOwner(),
            configuredPath = config.homeDashboard.trim(),
        )

    private fun invalidateHomeDashboardResolution(resetRetry: Boolean = true) {
        homeDashboardJob?.cancel()
        homeDashboardJob = null
        homeDashboardCheckingOwner = null
        homeDashboardResolution = null
        provisionalHomeDashboardEpoch = null
        homeDashboardAttempts.invalidate()
        if (resetRetry) admissionRetryPolicy.reset()
    }

    /** The one admission retry sequence — the automatic timer and the manual Retry button both run
     *  exactly this, so the two recovery paths cannot diverge. Only the button passes [resetBackoff]: a
     *  person asking again is also the consent to put a refused login to Home Assistant once more, which
     *  the timer must never do. */
    private fun retryAdmission(resetBackoff: Boolean) {
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        if (resetBackoff) HaCredentialManager.forgetRefusal()
        invalidateHomeDashboardResolution(resetRetry = resetBackoff)
        compatibilityCheckingOwner = null
        compatibilityReadyUrl = null
        compatibilityAttempts.invalidate()
        bridge.resetHandshake()
        buildAndLoad(activityConfig)
    }

    /** Top-visibility, not merely resumed: a translucent Overview can take top-resumed status without
     *  calling onPause, and repainting behind it is invisible work. The retry stays armed throughout. */
    private fun onAdmissionVisibilityChanged(visible: Boolean) {
        if (destroyed) return
        statusScreens.onAdmissionVisibilityChanged(visible)
        // Coming forward is what makes a microphone foreground service startable again on Android 14,
        // so a claim the platform refused while the panel was in the background is retried here.
        if (visible) ServiceVoiceAudio.notifyActivityForeground()
    }

    /** Resolve before WebView creation; entity learning may be disabled or may never have scanned. */
    /** A dashboard- or bridge-phase block replaces the admission verdict with BLOCKED, so the compatibility pass
     *  that admitted this URL no longer stands: a later rebuild must re-admit (recording ADMITTED again)
     *  rather than reuse it, or status keeps naming the block over a dashboard that rendered. */
    private fun showDashboardBlocked(title: String, detail: String, outcome: AdmissionOutcome) {
        compatibilityReadyUrl = null
        statusScreens.showBlockedAdmissionScreen(title, detail, outcome)
    }

    private fun resolveHomeDashboardAndLoad(config: Config) {
        val owner = homeDashboardOwner(config)
        val owned = homeDashboardResolution?.takeIf { it.owner == owner && config.canOpenCentralAutoHome(it.resolution.path) }
        if (owned == null && homeDashboardResolution?.owner == owner) homeDashboardResolution = null
        fun cachedPath() = config.cachedHomeDashboardLaunchPath()?.takeIf { config.canOpenCentralAutoHome(it) }
        if (owned != null && owned.confirmed) {
            val path = owned.resolution.path
            if (path == null) {
                showDashboardBlocked(
                    getString(R.string.no_dashboard_title),
                    getString(R.string.no_dashboard_detail),
                    AdmissionOutcome.NO_LEGAL_DASHBOARD,
                )
            } else {
                buildCompatibleAndLoad(config, path)
            }
            return
        }
        // Launch accelerator, no-renderer branch. This is the ordinary cold-start route — a fresh
        // process (and a genuine activity recreation, which brings a new instance with a null `web`)
        // arrives here, not at the still-held-renderer branch below. It also carries every rebuild
        // that tore the renderer down first, which is why it comes BEFORE the in-flight-job early
        // return: a renderer crash while the authenticated resolution is running would otherwise
        // leave the panel blank until that resolution finishes or fails, defeating the immediate
        // cached fallback at the one moment it is most needed.
        if (web == null) {
            (owned?.resolution?.path ?: cachedPath())?.let { path ->
                if (owned == null) {
                    homeDashboardResolution = OwnedHomeDashboardResolution(
                        owner,
                        EntityLearningProtocol.HomeDashboardResolution(
                            path, EntityLearningProtocol.HomeDashboardSource.CACHED,
                        ),
                        confirmed = false,
                    )
                }
                Log.i(
                    TAG,
                    "home dashboard cache-accelerated launch path=$path renderer=none " +
                        "(cold start or rebuild) — the authenticated resolution refreshes behind it",
                )
                buildCompatibleAndLoad(config, path)
                provisionalHomeDashboardEpoch = dashboardNavigationEpoch
            }
        }
        if (homeDashboardCheckingOwner == owner && homeDashboardJob?.isActive == true) return
        homeDashboardJob?.cancel()
        val ticket = homeDashboardAttempts.start(owner)
        homeDashboardCheckingOwner = owner
        // Launch accelerator, still-held-renderer branch: the last path a live resolution produced for
        // this exact owner (endpoint + credential + configured home_dashboard) navigates immediately,
        // and the authenticated resolution below re-runs behind the rendering page. Its answer always
        // wins — the same path confirms the page, a different one corrects it, a confirmed empty list
        // clears the cache.
        //
        // Reachable only when this activity instance still holds a renderer from an earlier load (an
        // in-process relaunch or admission retry, where no teardown intervened). The branch above has
        // already accelerated every launch that started with no renderer, and its provisional
        // resolution makes `provisionalPath` non-null, so the two sites are mutually exclusive.
        var provisionalPath = homeDashboardResolution?.takeIf { it.owner == owner && !it.confirmed }
            ?.resolution?.path
        if (provisionalPath == null && owned == null) {
            cachedPath()?.let { cached ->
                provisionalPath = cached
                homeDashboardResolution = OwnedHomeDashboardResolution(
                    owner,
                    EntityLearningProtocol.HomeDashboardResolution(
                        cached, EntityLearningProtocol.HomeDashboardSource.CACHED,
                    ),
                    confirmed = false,
                )
                Log.i(
                    TAG,
                    "home dashboard cache-accelerated launch path=$cached renderer=held " +
                        "(relaunch over the renderer this activity still holds) — " +
                        "the authenticated resolution refreshes behind it",
                )
                buildCompatibleAndLoad(config, cached)
                provisionalHomeDashboardEpoch = dashboardNavigationEpoch
            }
        }
        // Not a renderer CHECKING: compatibility already admitted this renderer, and recording CHECKING here
        // outlived the dashboard it loaded (status `checking` while rendered, after every launch-cache miss).
        if (provisionalPath == null && root !is DashboardLoadingScreen) statusScreens.showV2CompatibilityScreen(
            getString(R.string.selecting_ha_dashboard), getString(R.string.selecting_ha_dashboard_detail), null,
            AdmissionRetryClass.MANUAL_ONLY, null, getString(R.string.notice_hero_finding_dashboards), getString(R.string.notice_line_ha_dashboard),
        )
        homeDashboardJob = activityScope.launch {
            val resolution = withContext(Dispatchers.IO) {
                EntityLearningRuntime.resolveHomeDashboard(
                    owner.configuredPath,
                    stillCurrent = {
                        !destroyed && BuiltinDashboard.ownsActivity(activityOwner) &&
                            homeDashboardAttempts.owns(ticket, homeDashboardOwner(activityConfig))
                    },
                    // Refreshing behind a rendered provisional page PROMISES a live answer, so the
                    // process-local authority must not answer for it: a warm relaunch would
                    // otherwise miss an account-default change, a removed dashboard or revoked
                    // access and confirm the cached path against a stale in-process result.
                    forceLive = provisionalPath != null || (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY &&
                        io.panelassistant.android.util.DashboardPath.followsAccountDefault(owner.configuredPath)),
                )
            }
            val currentConfig = activityConfig
            val currentOwner = homeDashboardOwner(currentConfig)
            if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner) ||
                !homeDashboardAttempts.owns(ticket, currentOwner)
            ) return@launch
            homeDashboardCheckingOwner = null
            val shownPath = homeDashboardResolution
                ?.takeIf { it.owner == currentOwner && !it.confirmed }
                ?.resolution?.path
            if (resolution == null) {
                // A transient failure neither erases the persisted cache nor tears down the page it
                // admitted: with the provisional dashboard rendering, retry quietly behind it.
                if (shownPath == null || web == null) {
                    showDashboardBlocked(
                        getString(R.string.dashboard_list_unavailable),
                        getString(R.string.dashboard_list_unavailable_detail),
                        AdmissionOutcome.DASHBOARD_LIST_UNREADABLE,
                    )
                } else {
                    statusScreens.cancelAdmissionAutoRetry()
                    admissionRetryPolicy.nextDelayMs(
                        admissionRetryClass(AdmissionOutcome.DASHBOARD_LIST_UNREADABLE),
                    )?.let { statusScreens.armAdmissionAutoRetry(it, getString(R.string.dashboard_list_unavailable)) }
                }
                return@launch
            }
            admissionRetryPolicy.reset()
            if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) currentConfig.synchronizedTransaction {
                io.panelassistant.android.dashboard.AutoScopeVerification.rendererResolved(currentConfig, resolution.path)
            }
            homeDashboardResolution = liveHomeDashboardResolution(currentOwner, resolution)
            updateSubstituteChip()
            val launchOwner = HomeDashboardLaunchCache.ownerFingerprint(
                currentOwner.authOwner, currentOwner.configuredPath,
            )
            if (resolution.path == null) {
                // Confirmed by a COMPLETED list read — distinct from the transient branch above: the
                // account has no legal dashboards, so replaying the cache next launch would navigate
                // somewhere the list just proved unreachable. The cache goes with the screen.
                if (!currentConfig.clearHomeDashboardLaunchPathIfOwned(launchOwner)) {
                    // The durable delete did not commit, so the stale row is still there for the next
                    // launch (or a Retry) to replay. Reporting the settled no-dashboard state here
                    // would claim a convergence that did not happen; keep the retry armed instead so
                    // the invalidation is attempted again.
                    Log.e(TAG, "home dashboard cache invalidation did not commit — retrying before settling")
                    showDashboardBlocked(
                        getString(R.string.no_dashboard_title),
                        getString(R.string.no_dashboard_cache_clear_detail),
                        AdmissionOutcome.DASHBOARD_LIST_UNREADABLE,
                    )
                    return@launch
                }
                showDashboardBlocked(
                    getString(R.string.no_dashboard_title),
                    getString(R.string.no_dashboard_detail),
                    AdmissionOutcome.NO_LEGAL_DASHBOARD,
                )
                return@launch
            }
            currentConfig.setHomeDashboardLaunchPathIfOwned(launchOwner, resolution.path)
            // The home is known now: where the page goes home is the configured one.
            embodiment.reconciled(mapOf("home_dashboard" to rendererShownValue(currentConfig, "home_dashboard")), connected = frontendConnected)
            publishPendingSettings()
            Log.i(TAG, "home dashboard resolved source=${resolution.source} path=${resolution.path}")
            val provisionalEpoch = provisionalHomeDashboardEpoch
            provisionalHomeDashboardEpoch = null
            when {
                shownPath == null || web == null -> buildCompatibleAndLoad(currentConfig, resolution.path)
                HomeDashboardLaunchCache.refreshOutcome(shownPath, resolution) ==
                    HomeDashboardLaunchCache.RefreshOutcome.CORRECTED -> {
                    // A navigation chosen AFTER the provisional page (Home Assistant navigate, idle return,
                    // pull-to-refresh target, a relaunch load) outranks the correction: the resolved
                    // value is already stored for every later navigation, but the page the user is
                    // looking at is not yanked back.
                    if (dashboardNavigationEpoch != provisionalEpoch) {
                        Log.i(
                            TAG,
                            "home dashboard corrected $shownPath -> ${resolution.path} in store only — newer navigation wins on screen",
                        )
                    } else {
                        Log.i(TAG, "home dashboard corrected $shownPath -> ${resolution.path} (cached path superseded)")
                        navigateAfterHomeDashboardCorrection(resolution.path)
                    }
                }
                else -> Unit // CONFIRMED — the rendering page is already the resolved dashboard
            }
        }
    }

    /** Move an already rendering page onto the corrected home dashboard: instantly over the external
     *  bus when the frontend is live, otherwise a fresh load of the corrected target — a mid-load or
     *  interstitial page would otherwise finish on the superseded dashboard and stay there.
     *
     *  A bus navigate has no page-load events, so its completion is PROVEN, not assumed: one bounded
     *  verification reads the page's location afterwards and, if the correction did not land (and no
     *  newer navigation arrived meanwhile), escalates to the full corrected load, whose handshake
     *  watchdog then owns convergence. Without this a silently dropped bus command would leave the
     *  screen on the superseded dashboard while store and resolution both claim the corrected one. */
    private fun navigateAfterHomeDashboardCorrection(path: String) {
        val w = web ?: return
        if (frontendConnected && !authLatched && !interstitialShown) {
            sendBusNavigate(path)
            val issuedEpoch = dashboardNavigationEpoch
            val generation = rendererGeneration
            main.postDelayed(
                {
                    if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return@postDelayed
                    if (!rendererCurrent(generation, web) || dashboardNavigationEpoch != issuedEpoch) return@postDelayed
                    val currentPath = runCatching { android.net.Uri.parse(web?.getUrl()).path }.getOrNull()
                    if (!HomeDashboardLaunchCache.correctionConverged(currentPath, path)) {
                        Log.w(TAG, "home dashboard correction unverified after bus navigate — loading the corrected target")
                        loadCorrectedHomeDashboard()
                    }
                },
                CORRECTION_VERIFY_MS,
            )
            return
        }
        loadCorrectedHomeDashboard()
    }

    /** Full-load half of the correction: the same rotate + load + watchdog route every other fresh
     *  navigation uses, reading the corrected target through [currentUrl]. */
    private fun loadCorrectedHomeDashboard() {
        val w = web ?: return
        val config = activityConfig
        // Unresolved here means the owner moved after the correction; its rebuild loads the new home.
        val home = resolvedHomeDashboard(config) ?: return
        if (!rotateBusDocument(w, config, rendererGeneration)) return
        noteDeliberateDashboardNavigation()
        val target = currentUrl(config, home)
        noteAppNavigationTarget(android.net.Uri.parse(target).path.orEmpty())
        bridge.expectPageStart(target)
        w.loadUrl(target)
        pacer.loadStarted()
    }

    private fun buildCompatibleAndLoad(config: Config, homePath: String) {
        val createSequence = ++rendererCreateSequence
        rendererCreateJob?.cancel()
        rendererCreateJob = null
        rendererCreateHomePath = null
        if (destroyed || !BuiltinDashboard.ownsActivity(activityOwner)) return
        if (compatibilityReadyUrl != config.haEffectiveUrl.trim().trimEnd('/')) return
        if (!config.canOpenCentralAutoHome(homePath)) {
            // A newer live HOME resolution disagrees with the set still bound by the last hello.
            // The changed launch path wakes transport. Re-admit on the normal bounded retry.
            showDashboardBlocked(getString(R.string.dashboard_list_unavailable),
                getString(R.string.dashboard_list_unavailable_detail), AdmissionOutcome.DASHBOARD_LIST_UNREADABLE)
            return
        }
        if (entityGate.holdsRenderer(config)) {
            entityGate.showWaitingForEntityBootstrap()
            return
        }
        // Keep the ordinary non-served and released-hold routes synchronous. Large served lists are
        // inspected and freshly prepared off main only after this independent create admission.
        if (!config.dashboardEntityServerManaged || RendererEntityHold.released != null) {
            createCompatibleAndLoad(config, homePath)
            return
        }
        // Every actual create converges here, including cache/cold/crash routes that bypass rebuildFor.
        // Capture without consuming navigation; only the final admitted load may take that request.
        val filterEpoch = entityGate.filterPreparationEpoch
        val generation = rendererGeneration
        val compatibility = compatibilityOwner(config)
        val homeOwner = homeDashboardOwner(config)
        val target = config.dashboardEntityTargetKey
        val navigate = BuiltinDashboard.navPath
        val instance = config.dashboardEntityInstanceKey
        val origin = config.dashboardEntityInstanceOrigin
        fun current() = !destroyed && BuiltinDashboard.ownsActivity(activityOwner) &&
            createSequence == rendererCreateSequence && generation == rendererGeneration &&
            filterEpoch == entityGate.filterPreparationEpoch &&
            compatibilityReadyUrl == compatibility.normalizedUrl &&
            compatibility == compatibilityOwner(activityConfig) && homeOwner == homeDashboardOwner(activityConfig) &&
            resolvedHomeDashboard(activityConfig) == homePath && activityConfig.canOpenCentralAutoHome(homePath) &&
            BuiltinDashboard.navPath == navigate &&
            target == activityConfig.dashboardEntityTargetKey &&
            instance == activityConfig.dashboardEntityInstanceKey && origin == activityConfig.dashboardEntityInstanceOrigin &&
            RendererEntityHold.released == null && !entityGate.holdsRenderer(activityConfig)
        rendererCreateHomePath = homePath
        rendererCreateJob = activityScope.launch {
            val prepared = entityGate.prepareEntityFilterForCreate(config, instance, origin, ::current) ?: return@launch
            if (!current()) return@launch
            entityGate.configureEntityFilter(config, prepared)
            if (entityGate.holdsRenderer(config)) {
                entityGate.showWaitingForEntityBootstrap()
                return@launch
            }
            if (!current()) return@launch
            rendererCreateHomePath = null
            createCompatibleAndLoad(config, homePath)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createCompatibleAndLoad(config: Config, homePath: String) {
        // Admission succeeded: a surviving blocked-screen timer firing under the live dashboard would
        // tear it down to re-probe, so it dies here, and the back-off starts fresh next time.
        statusScreens.cancelAdmissionAutoRetry()
        admissionRetryPolicy.reset()
        entityGate.onRendererAdmitted()
        val generation = rendererGate.open()
        rendererGeneration = generation
        rendererRoute = HaConnectionRoutes.current(config)
        // The page carries a live HA session, so only expose the WebView's DevTools socket when network
        // adb is deliberately on (a debug posture) — not by default. The CDP relay (also off by default)
        // is the LAN publisher on top of this.
        updateDashboardWebViewDebugging(config)
        // A rebuild (renderer crash) discards the old root that held any fullscreen (onShowCustomView)
        // view. Clear the stale references so the crash didn't leave customView non-null — otherwise every
        // future onShowCustomView would be rejected and fullscreen video would be permanently broken.
        customView = null
        customViewCallback = null
        bridge.openDocumentForCreate(config, generation)
        val w = try {
            createWebView(config, generation)
        } catch (e: Throwable) {
            bridge.abandonCreate()
            if (e is EntityFilterInterceptorUnavailable) {
                entityGate.showWaitingForEntityBootstrap()
                return
            }
            if (e is ExternalV2BridgeUnavailable) {
                showDashboardBlocked(
                    getString(R.string.home_assistant_could_not_open),
                    getString(R.string.home_assistant_could_not_open_detail),
                    AdmissionOutcome.BRIDGE_ATTACH_FAILED,
                )
                return
            }
            // A missing / updating / broken system WebView (exactly the population WebView-auto-heal
            // targets) throws here. As a HOME activity we must not crash — Android would relaunch us
            // into a crash-loop — so fall back to the admin launcher. This consumes the rebuild budget
            // too: the kiosk/watchdog loops relaunch us, createWebView throws again, and without the
            // budget that cycle would churn forever; with it the renderer latches after a burst and
            // retries once per cooldown (plenty for a WebView update to finish installing).
            Log.e(TAG, "system WebView unavailable — falling back to admin launcher", e)
            BuiltinDashboard.consumeRebuildBudget(SystemClock.elapsedRealtime())
            fallbackToLauncher()
            return
        }
        entityGate.onRendererCreated()
        web = w
        builtAuthOwner = config.haAuthSnapshot().stableOwner()
        shownPage.forget()
        embodiment.built(rendererValues { true })
        // Wrap in a pull-to-refresh layout: a drag that starts at the very top edge of the screen and
        // pulls down reloads the current page (no app relaunch). The gesture is gated on
        // its ORIGIN (see EdgePullRefreshLayout) — a downward drag that begins inside the dashboard
        // content never triggers it, so scrolling views and adjusting cards behave normally (#29).
        // The spinner is cleared when the page finishes (or errors) — see the WebViewClient.
        // The pull is the `edge_top` gesture: Reload by default, as before; another binding runs that action.
        val refresh = EdgePullRefreshLayout(this) { gestureAction(PanelGestures.EDGE_TOP) }.apply {
            addView(w.view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            setOnRefreshListener(::onTopPull)
        }
        swipe = refresh
        // A dark root behind the (transparent) WebView so a reload never flashes white — very visible on
        // a wall panel at night. Also hosts the fullscreen-video view from onShowCustomView. The root is a
        // DashboardGestureFrame so a bottom-edge swipe-up reveals the soft navbar in-process (see the class) —
        // replacing the service's overlay strip that made the dashboard's bottom band tap-dead — and the
        // configurable gestures are recognised where every touch passes.
        val container = DashboardGestureFrame(
            this,
            enabled = { BuiltinDashboard.navbarSwipeEnabled },
            onSwipeUp = { BuiltinDashboard.requestNavbarReveal() },
            gesturesEnabled = { pacer.screenAwake },
            action = ::gestureAction,
            onGesture = ::dispatchGesture,
        ).apply {
            setBackgroundColor(BG_DARK)
            addView(refresh, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        replaceRoot(container)
        setContentView(container)
        statusScreens.clearRerender()
        noteDeliberateDashboardNavigation()
        // Attached to the same frame the fullscreen-video view uses, so the dashboard keeps rendering
        // underneath. Seeded from the CURRENT state because a renderer rebuilt mid-outage must not come
        // up looking calm.
        lifecycleBar = HaLifecycleBar.attach(this, container, ::ownAdmission, w) { visible ->
            if (rendererCurrent(generation, w)) {
                w.evaluate(InjectionScript.lifecycleNoticeJs(visible), null)
            }
        }
        redrawLifecycleBar()
        whenTextReady {
            if (!rendererCurrent(generation, w) || networkChip != null) return@whenTextReady
            w.installNotificationLabels(
                io.panelassistant.android.i18n.CatalogueLoader.assets(this)
                    .strings(io.panelassistant.android.i18n.CatalogueLoader.nativeLocale(config.uiLanguage)),
                config,
            )
            networkChip = HaNetworkChip.attach(this, container)
            substituteChip = DashboardSubstituteChip.attach(this, container)
            updateSubstituteChip()
            redrawLifecycleBar()
        }
        if (authLatched) {
            // The refusal survived the rebuild (a renderer crash, a route failover): the new WebView shows
            // the latch page, not a dashboard load the latch would leave uncovered and unretried.
            renderAuthLatchPage()
            if (!pacer.screenAwake) pacer.scheduleDarkSettle()
            return
        }
        // A reload accepted after this page is chosen keeps its own relaunch.
        val observedReloads = BuiltinDashboard.reloadRequests()
        val target = currentUrl(config, homePath)
        noteAppNavigationTarget(android.net.Uri.parse(target).path.orEmpty())
        bridge.expectPageStart(target)
        w.loadUrl(target)
        pacer.loadStarted(satisfiesReloadsUpTo = observedReloads)
        // buildAndLoad is reached from service-triggered singleTask intents and renderer recovery as
        // well as initial startup. Own dark settling here so no caller can leave a replacement WebView
        // running indefinitely behind a sleeping display while it waits for a connection callback.
        if (!pacer.screenAwake) pacer.scheduleDarkSettle()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        config: Config,
        generation: Long,
    ): DashboardSurface {
        val onThemeSignature: (String) -> Unit = {
            dashboardThemeSignature = it
            dashboardThemePolicy = config.dashboardTheme
            dashboardNativeAssist = io.panelassistant.android.assist.DashboardAssist.offered(config::dashboardAssistRemembered)
        }
        DashboardEngine.bundled?.let { return createBundledSurface(it, config, generation, onThemeSignature) }
        return createDashboardWebView(this, config, activityOwner, onThemeSignature, entityGate, bridge, onPageMedia = {
            pageMediaInstalled = it
        }).apply {
            webChromeClient = dashboardChromeClient(generation)
            webViewClient = object : WebViewClient() {
                // A dead renderer process must not take the app down with it: rebuild the WebView in place
                // (else Android kills the whole process + the panel's HTTP service), but within a budget
                // so a reliably-crashing page falls back to the admin launcher instead of spinning.
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    surfaceGone(view as DashboardSurface, generation, detail.didCrash()) {
                        // Clear a potentially corrupted Chromium cache before rebuilding (best-effort).
                        runCatching { view.clearCache(true) }
                        try {
                            (view.parent as? android.view.ViewGroup)?.removeView(view)
                        } finally {
                            view.destroy()
                        }
                    }
                    return true
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    !surfaceLoadAllowed(view as DashboardSurface, config, generation, request.url.toString(), request.isForMainFrame)

                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) =
                    surfacePageStarted(view as DashboardSurface, config, generation, url)

                override fun onPageCommitVisible(view: WebView, url: String) =
                    surfacePageShown(view as DashboardSurface, config, generation, url)

                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) =
                    surfaceHistoryChanged(view as DashboardSurface, generation, url)

                override fun onPageFinished(view: WebView, url: String) =
                    surfacePageFinished(view as DashboardSurface, generation)

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) surfaceLoadFailed(view as DashboardSurface, generation, "${error.description}")
                }

                // HTTP errors are consulted ONLY for the main frame: a sub-resource 401/404 (a HACS module,
                // a picture card) is that card's problem, not the page's — reacting to it (HACA's early
                // mistake) turns one broken card into a broken dashboard.
                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: android.webkit.WebResourceResponse,
                ) {
                    if (request.isForMainFrame) surfaceHttpError(view as DashboardSurface, generation, errorResponse.statusCode)
                }
            }
        }
    }

    /** A surface drawn by this build's bundled engine, with the same document-start set as the WebView's. */
    private fun createBundledSurface(
        engine: BundledDashboardEngine,
        config: Config,
        generation: Long,
        onThemeSignature: (String) -> Unit,
    ): DashboardSurface = engine.createSurface(this, surfaceEvents(config, generation)).apply {
        installDashboardDocument(this@DashboardActivity, config, activityOwner, onThemeSignature, entityGate, bridge) {
            pageMediaInstalled = it
        }
    }

    // What a dashboard surface reports, whichever engine draws it. Each takes the surface the engine named
    // and the generation it was built for, and ignores a surface that is no longer the current one.

    private fun surfaceEvents(config: Config, generation: Long) = object : DashboardSurfaceEvents {
        override fun gone(surface: DashboardSurface, crashed: Boolean, release: () -> Unit) =
            surfaceGone(surface, generation, crashed, release)
        override fun loadAllowed(surface: DashboardSurface, url: String, mainFrame: Boolean) =
            surfaceLoadAllowed(surface, config, generation, url, mainFrame)
        override fun pageStarted(surface: DashboardSurface, url: String) = surfacePageStarted(surface, config, generation, url)
        override fun pageShown(surface: DashboardSurface, url: String) = surfacePageShown(surface, config, generation, url)
        override fun historyChanged(surface: DashboardSurface, url: String) = surfaceHistoryChanged(surface, generation, url)
        override fun pageFinished(surface: DashboardSurface) = surfacePageFinished(surface, generation)
        override fun loadFailed(surface: DashboardSurface, description: String) = surfaceLoadFailed(surface, generation, description)
        override fun alert(surface: DashboardSurface, message: String, done: () -> Unit) =
            surfaceAlert(surface, generation, message, done)
        override fun confirm(surface: DashboardSurface, message: String, answer: (Boolean) -> Unit) =
            surfaceConfirm(surface, generation, message, answer)
        override fun captureRequested(surface: DashboardSurface, request: CaptureRequest) =
            captureRequested(rendererCurrent(generation, surface), request)
    }

    /** A page asks to capture media: the microphone, for a Home Assistant page the owner admitted, once it is free. */
    private fun captureRequested(current: Boolean, request: CaptureRequest) {
        if (!current) { request.deny(); return }
        val config = activityConfig
        val admitted = webViewCaptureGrants(
            requested = request.resources,
            permissionHeld = { permission ->
                ContextCompat.checkSelfPermission(this@DashboardActivity, permission) == PackageManager.PERMISSION_GRANTED
            },
            fromHomeAssistant = dashboardNavigationAllowed(
                config.haEffectiveUrl, request.origin,
                allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config),
            ),
            webViewCaptureAllowed = MicrophoneAdmission.webViewCaptureAllowed,
            muteUnenforceable = { !pageMicrophoneAdmitted() },
        )
        if (admitted.isEmpty()) request.deny() else pageMicrophone().request(request, admitted)
    }

    /** The surface's renderer died. [release] frees the dead surface's engine resources; the bridge's
     *  registrations are retired first, because retiring them still calls the engine. */
    private fun surfaceGone(surface: DashboardSurface, generation: Long, crashed: Boolean, release: () -> Unit) {
        Log.w(TAG, "renderer process gone (crash=$crashed)")
        val owned = rendererCurrent(generation, surface)
        try {
            if (owned) {
                rendererGate.invalidate()
                bridge.invalidateForCrash()
            }
        } finally {
            release()
        }
        if (owned) {
            pageMicrophoneOwner?.end()
            detachLifecycleBar()
            web = null
            shownPage.forget()
            on(RendererEvent.TORN_DOWN) // drop the dead page's cover, or the rebuilt page's first error can't raise one
            pacer.stop()
            runCatching { customViewCallback?.onCustomViewHidden() }
            customView = null
            customViewCallback = null
            rebuildAfterCrash()
        }
    }

    /**
     * Whether [url] may load in [surface]. Navigation stays on the dashboard authority (the panel has no
     * browser): a same-host HTTP dashboard may upgrade to HTTPS behind a proxy/HSTS, but an HTTPS dashboard
     * may never downgrade and hand its external-auth bridge to cleartext content.
     */
    private fun surfaceLoadAllowed(
        surface: DashboardSurface,
        config: Config,
        generation: Long,
        url: String,
        mainFrame: Boolean,
    ): Boolean {
        if (!rendererCurrent(generation, surface)) return false
        val allowed = dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))
        if (allowed && mainFrame) {
            // Ownership transfers when the navigation BEGINS. The history callback alone is too late: a
            // correction completing between the two would overwrite a navigation the user had already started.
            if (observedDashboardNavigationIsForeign(url)) noteDeliberateDashboardNavigation()
            if (!rotateBusDocument(surface, config, generation)) return false
            bridge.expectPageStart(url)
            pacer.loadStarted()
        }
        return allowed
    }

    private fun surfacePageStarted(surface: DashboardSurface, config: Config, generation: Long, url: String) {
        if (!rendererCurrent(generation, surface)) return

        Log.d(TAG, "page load started (ha=${dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))})")
        val expected = bridge.consumeExpectedPageStart()
        if (!dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))) {
            // Native recovery/auth-latch documents are intentionally bridge-free. Their
            // loadData navigation also reaches this callback, so never let the redirect
            // backstop reattach either V2 object to an opaque/local document.
            loadingScreen?.dismiss()
            bridge.suspend(surface)
            return
        }
        if (expected == url) return
        // Redirects and renderer-initiated reloads can bypass shouldOverrideUrlLoading. They
        // are real navigations that were previously only claimed at doUpdateVisitedHistory,
        // leaving a window in which a delayed correction could still win; claim here too.
        // `expected == url` above already returned for echoes of app-issued loads.
        if (observedDashboardNavigationIsForeign(url)) noteDeliberateDashboardNavigation()
        // Rotate only the typed document context here; both listeners were attached before the
        // first load and remain installed throughout this navigation.
        runCatching { bridge.beginDocument(surface, config, generation) }
            .onSuccess { pacer.loadStarted() }
            .onFailure {
                Log.e(TAG, "secure V2 document rotation failed", it)
                showDashboardBlocked(
                    getString(R.string.home_assistant_stopped_loading),
                    getString(R.string.home_assistant_stopped_loading_detail),
                    AdmissionOutcome.BRIDGE_ATTACH_FAILED,
                )
            }
    }

    /**
     * The page now on screen. A page start is documented as a load STARTING, and a load that hangs leaves
     * the previous page drawn; this fires only once that previous page will no longer be drawn, so a hung
     * load can never make a retry believe Home Assistant is showing.
     */
    private fun surfacePageShown(surface: DashboardSurface, config: Config, generation: Long, url: String) {
        if (!rendererCurrent(generation, surface)) return
        shownPage.onCommitVisible(url)
        // Non-HA documents (the reconnecting page) suspended the bus session in surfacePageStarted, so
        // only a Home Assistant document can commit here.
        bridge.commitDocument(generation)
        Log.d(TAG, "page shown (ha=${dashboardNavigationAllowed(config.haEffectiveUrl, url, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))})")
    }

    /**
     * Real navigation inside Home Assistant's own frontend — a tapped link, a back gesture, or an SPA
     * history change that never starts a page load. The launch-cache correction must observe THIS, not
     * only the app's own dispatch sites: a user who walks away from the provisional dashboard while the
     * background answer is still pending would otherwise be yanked back by the delayed correction.
     */
    private fun surfaceHistoryChanged(surface: DashboardSurface, generation: Long, url: String) {
        if (!rendererCurrent(generation, surface)) return
        onPageHistory(url)
        if (observedDashboardNavigationIsForeign(url)) noteDeliberateDashboardNavigation()
    }

    /** Stop the pull-to-refresh spinner once the (main-frame) load settles, success or error, so it never
     *  spins forever on a hung reload. */
    private fun surfacePageFinished(surface: DashboardSurface, generation: Long) {
        if (!rendererCurrent(generation, surface)) return
        bridge.finishDocument(generation)
        swipe?.isRefreshing = false
        // A reload creates a new document even if the card's visibility did not change.
        surface.evaluate(InjectionScript.lifecycleNoticeJs(
            haLifecycleNoticeState(
                io.panelassistant.android.sensors.HaLifecycleRuntime.snapshot(),
                RendererAdmissionRuntime.current()?.takeIf { it.owner == activityOwner },
            ) != null,
        ), null)
        // HA's frontend viewport can override pre-load zoom; restore the configured
        // built-in renderer scale once the document finishes loading.
        applyZoom()
    }

    /** The page's `confirm()`. Showing a dialog on a finishing/destroyed activity throws BadTokenException and
     *  takes the whole process down; if it can't show, the call is refused so the frontend isn't left hung. */
    private fun surfaceConfirm(surface: DashboardSurface, generation: Long, message: String, answer: (Boolean) -> Unit) {
        if (!rendererCurrent(generation, surface) || isFinishing || isDestroyed) { answer(false); return }
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> answer(true) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> answer(false) }
            .setOnCancelListener { answer(false) }
            .show()
    }

    /** The page's `alert()`, ended however the dialog closes. */
    private fun surfaceAlert(surface: DashboardSurface, generation: Long, message: String, done: () -> Unit) {
        if (!rendererCurrent(generation, surface) || isFinishing || isDestroyed) { done(); return }
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> done() }
            .setOnCancelListener { done() }
            .show()
    }

    /** The main-frame load failed: replace the engine's own error page with the reconnecting screen, and
     *  the handshake watchdog retries it. Engines deliver this on the UI thread. */
    private fun surfaceLoadFailed(surface: DashboardSurface, generation: Long, description: String) {
        if (!rendererCurrent(generation, surface)) return
        swipe?.isRefreshing = false
        showReconnecting(description.replace("<", "&lt;"))
    }

    /** A main-frame HTTP error only logs; recovery is the handshake watchdog's job (no `connected` will
     *  arrive, so it reloads with backoff). */
    private fun surfaceHttpError(surface: DashboardSurface, generation: Long, status: Int) {
        if (!rendererCurrent(generation, surface)) return
        swipe?.isRefreshing = false
        loadingScreen?.dismiss()
        Log.w(TAG, "main-frame HTTP $status")
    }

    /**
     * Without a WebChromeClient, three dashboard interactions fail SILENTLY: JS `confirm()` (the frontend
     * uses it for destructive actions — the UI hangs on an unanswered result), fullscreen video, and
     * getUserMedia permission requests. This provides the minimum: native dialogs for confirm/alert,
     * fullscreen show/hide, and a permission handler that grants the microphone to Home Assistant's own
     * pages when the owner's setting allows it (the wake word steps aside while the page records), and
     * refuses the camera outright, because the camera trial's session owner is the only thing allowed to
     * open the device and a page's `getUserMedia()` is not one of its subscribers. Anything else is
     * denied explicitly so the card shows its own error instead of hanging.
     */
    private fun dashboardChromeClient(generation: Long) = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            DashboardConsoleLog.log(message.messageLevel().name, message.message(), message.sourceId(), message.lineNumber())
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            surfaceConfirm(view as DashboardSurface, generation, message) { if (it) result.confirm() else result.cancel() }
            return true
        }

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            surfaceAlert(view as DashboardSurface, generation, message) { result.confirm() }
            return true
        }

        /** Never trap a touchless panel behind a "leave this page?" dialog. */
        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            result?.confirm()
            return true
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (!rendererCurrent(generation)) { callback.onCustomViewHidden(); return }
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view
            customViewCallback = callback
            root?.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        override fun onHideCustomView() {
            if (!rendererCurrent(generation)) return
            customView?.let { root?.removeView(it) }
            customView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
        }

        override fun onPermissionRequest(request: PermissionRequest) =
            captureRequested(rendererCurrent(generation), WebViewCaptureRequest(request))

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            pageMicrophoneOwner?.cancel(WebViewCaptureRequest(request))
        }
    }

    companion object {
        internal const val TAG = "ha-paneld/dashboard"
        /** Camera trial: the CAMERA runtime-permission request raised when the camera
         *  setting turns on. Distinct from any other request code — this activity had none before. */
        private const val REQUEST_CAMERA_PERMISSION = 4801
        internal const val BG_DARK = PanelTokens.Overlay.DASHBOARD_DARK
        private const val CORRECTION_VERIFY_MS = 10_000L        // bus correction must prove itself by then
        private const val IDLE_CHECK_MS = 60_000L               // idle return-to-home tick
        private const val CARDS_POLL_MS = 250L
        private const val CARDS_WAIT_MS = 10_000L               // a dashboard with no cards, or fewer than before, still shows
        private const val NOT_A_DASHBOARD = -1
        /** How many cards the page draws in view, or [NOT_A_DASHBOARD] where Home Assistant shows another panel. */
        private const val DRAWN_CARDS_JS =
            "(function(){var m=document.querySelector('home-assistant'),n=0;" +
                "m=m&&m.shadowRoot&&m.shadowRoot.querySelector('home-assistant-main');" +
                "var p=m&&m.shadowRoot&&m.shadowRoot.querySelector('ha-panel-lovelace');if(!p)return -1;" +
                "(function walk(r){r.querySelectorAll('*').forEach(function(e){" +
                "if(e.localName==='ha-card'){var b=e.getBoundingClientRect();if(b.width&&b.height&&b.bottom>0&&b.top<innerHeight)n++;}" +
                "else if(e.shadowRoot)walk(e.shadowRoot);});})(p.shadowRoot||p);return n;})()"
        private const val FIRST_FRAME_HOLD_MS = 5_000L          // a config store still opening may not hide the app for longer
        private const val AUTH_INVALID_LATCH = 3                // consecutive auth-invalid events → latch
        private const val REFRESH_REJECT_LATCH = 2              // consecutive definitive refresh rejections → latch
    }
}

/** Normalize only the route portion; query values and fragments are opaque navigation state. */
internal fun normalizeDashboardTarget(rawTarget: String): String {
    val raw = rawTarget.trim()
    val suffixAt = listOf(raw.indexOf('?'), raw.indexOf('#')).filter { it >= 0 }.minOrNull() ?: raw.length
    return raw.substring(0, suffixAt).trim('/').plus(raw.substring(suffixAt))
}
