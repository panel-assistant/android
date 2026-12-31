package io.panelassistant.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import io.panelassistant.android.control.BottomSwipeDetector
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.control.exposeAsButton
import io.panelassistant.android.dashboard.InjectionScript
import io.panelassistant.android.gesture.PanelGestureRecognizer
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.gesture.PanelTouch
import io.panelassistant.android.util.DashboardTheme

private const val TAG = DashboardActivity.TAG

/**
 * A new dashboard WebView with its settings and every document-start script, installed in the order the
 * frontend needs them, and the frontend bridge's listeners attached (see [installDashboardDocument]). [DashboardActivity] adds its own
 * clients and loads the page. Throws [EntityFilterInterceptorUnavailable] or [ExternalV2BridgeUnavailable],
 * after destroying the view, when the renderer must not open.
 */
@SuppressLint("SetJavaScriptEnabled")
internal fun createDashboardWebView(
    activity: Activity,
    config: Config,
    activityOwner: Long,
    /** The theme policy baked into this WebView, recorded at the point it is baked. */
    onThemeSignature: (String) -> Unit,
    entityGate: DashboardEntityGate,
    bridge: DashboardFrontendBridge,
    /** Whether this WebView's pages run the page media script, so the owner's microphone mute reaches them. */
    onPageMedia: (Boolean) -> Unit,
): SystemDashboardSurface = SystemDashboardSurface(
    // CSS media queries (including HA's loading screen) do not use the JavaScript matchMedia shim.
    // AppCompat themes set both its own isLightTheme (read by WebView before Android 10) and the
    // framework attribute. A framework-only theme leaves the inherited app attribute unchanged.
    // Give the provider the panel's scheme before it can paint; Follow keeps the activity's theme.
    when (DashboardTheme.forcedDark(config.dashboardThemeEffective)) {
        false -> android.view.ContextThemeWrapper(activity, androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar)
        true -> android.view.ContextThemeWrapper(activity, androidx.appcompat.R.style.Theme_AppCompat_NoActionBar)
        null -> activity
    },
).apply {
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.allowContentAccess = false
    settings.allowFileAccess = false
    // Guard against a WebView bug that collapses fonts to unreadably small on some engines — the
    // HA Companion carries the same workaround (their PR #3353). 5px floors it without affecting
    // normal dashboard type.
    settings.minimumFontSize = 5
    // Camera cards / live feeds must start without a tap — the default (require user gesture) leaves
    // every stream paused on a touchless panel. (Not media-file playback, which stays out of scope.)
    settings.mediaPlaybackRequiresUserGesture = false
    activity.applyDashboardForceDark(this, DashboardTheme.forcedDark(config.dashboardThemeEffective))
    // The HA frontend relies on cookies (incl. third-party for some integrations).
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    installDashboardDocument(activity, config, activityOwner, onThemeSignature, entityGate, bridge, onPageMedia)
}

/**
 * Every document-start script of a dashboard surface, installed in the order the frontend needs them, and
 * the frontend bridge's listeners attached. Whichever engine draws the surface, the order is the same.
 * Throws [EntityFilterInterceptorUnavailable] or [ExternalV2BridgeUnavailable], after destroying the
 * surface, when the renderer must not open.
 */
internal fun DashboardSurface.installDashboardDocument(
    activity: Activity,
    config: Config,
    activityOwner: Long,
    onThemeSignature: (String) -> Unit,
    entityGate: DashboardEntityGate,
    bridge: DashboardFrontendBridge,
    onPageMedia: (Boolean) -> Unit,
) {
    val themeSignature = config.dashboardThemeEffective
    val forcedThemeDark = DashboardTheme.forcedDark(themeSignature)
    val documentStartOrigins = dashboardDocumentStartOrigins(config.haEffectiveUrl, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config))
    view.setBackgroundColor(dashboardBackground(forcedThemeDark))
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                InjectionScript.lifecycleNoticeJs(
                    haLifecycleNoticeState(
                        io.panelassistant.android.sensors.HaLifecycleRuntime.snapshot(),
                        RendererAdmissionRuntime.current()?.takeIf { it.owner == activityOwner },
                    ) != null,
                ),
                documentStartOrigins,
            )
        }
    }.onFailure { Log.w(TAG, "Home Assistant notice coordination unavailable", it) }
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(OfflineCopyScript.REMOVE, documentStartOrigins)
        }
    }.onFailure { Log.w(TAG, "Home Assistant's offline copy stays on this panel", it) }
    // No overscroll stretch/glow: a wall panel rarely scrolls, and the bounce looks out of place.
    view.overScrollMode = View.OVER_SCROLL_NEVER
    // Page zoom to match the HA Companion's default sizing (it scales by device density); pinch
    // stays off (no builtInZoomControls) — the zoom is a deliberate per-panel value (see applyZoom).
    setInitialScale((view.resources.displayMetrics.density * config.dashboardZoom).toInt())
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                InjectionScript.rejectionLoggingJs(),
                documentStartOrigins,
            )
        } else {
            Log.w(TAG, "no document-start support — dashboard rejection logging unavailable")
        }
    }.onFailure { Log.w(TAG, "dashboard rejection logging unavailable", it) }
    // Every frame of Home Assistant's origins, before any card script: a call that asks for the camera
    // too still gets the microphone, and the panel's microphone mute reaches the page's tracks.
    // Without the script the mute cannot reach a page, so the activity refuses pages the microphone while muted.
    onPageMedia(false)
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Each document reads the owner's microphone mute as it starts; a later change is pushed to it.
            exposeMicrophoneState(PageMicrophoneState { config.microphoneMute })
            addDocumentStartScript(
                view.resources.assets.open(PAGE_MEDIA_ASSET).bufferedReader().use { it.readText() },
                documentStartOrigins,
            )
            onPageMedia(true)
        } else {
            Log.w(TAG, "no document-start support — dashboard calls that ask for the camera get no audio")
        }
    }.onFailure { Log.w(TAG, "dashboard page media script unavailable", it) }
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                view.resources.assets.open("video-streams.js").bufferedReader().use { it.readText() },
                documentStartOrigins,
            )
        }
    }.onFailure { Log.w(TAG, "dashboard video figures unavailable", it) }
    // The colour-scheme policy runs on every panel and every Android version, and the signature is
    // recorded HERE rather than at the call site because this is the WebView it is baked into:
    // onNewIntent compares that signature against config to decide whether to rebuild.
    // The EFFECTIVE policy, so Ambient arrives here as the Dark, Light or Follow it currently
    // resolves to and bakes exactly the script that choice always has. Published so the service
    // can tell whether a new ambient verdict still has to reach this WebView.
    onThemeSignature(themeSignature)
    BuiltinDashboard.setAppliedThemeSignature(activityOwner, themeSignature)
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                ExternalAuthProtocol.dashboardThemePolicyJs(forcedThemeDark),
                documentStartOrigins,
            )
        } else if (forcedThemeDark != null) {
            // Never silently: without document-start the policy cannot reach the page before Home
            // Assistant reads its own store, so forcing would simply appear not to work.
            Log.w(TAG, "no document-start support — dashboard theme policy cannot be applied")
        }
    }
    // Seed the dashboard's DEFAULT colour scheme through HA's own per-device theme store, before
    // any page script runs — only when the panel has no system dark mode (the Display-card toggle
    // population) and only if the user hasn't picked a theme in HA (see selectedThemeJs).
    //
    // Suppressed while a policy is forcing: both write the same field, and dark_mode's seed would
    // be a second authority over it. Under Follow this is byte-identical to before, which is what
    // leaves dark_mode's meaning unchanged.
    if (android.os.Build.VERSION.SDK_INT < 29 && forcedThemeDark == null) runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                ExternalAuthProtocol.selectedThemeJs(config.darkMode, onlyIfAbsent = true),
                documentStartOrigins,
            )
        }
    }
    // Force panel-appropriate HA frontend prefs on this WebView's FIRST run: hide the sidebar,
    // never suspend the websocket when idle, no haptics. HA's defaults are wrong for a wall panel
    // and don't carry over from the Companion, and most users don't know these settings exist —
    // so seed them once (self-gated by a localStorage sentinel), then leave them user-changeable.
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                ExternalAuthProtocol.panelDefaultsJs(),
                documentStartOrigins,
            )
        }
    }
    // Installed whatever Panel notifications says, so turning it on needs no reload: delivery reads the setting.
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT) &&
            exposeNotificationAdmission(bridge.notificationAdmission)
        ) {
            addDocumentStartScript(
                view.resources.assets.open("notifications.js").bufferedReader().use { it.readText() },
                documentStartOrigins,
            )
        }
    }.onFailure { Log.w(TAG, "panel notifications unavailable", it) }
    entityGate.installDocumentStartFilter(this, config, documentStartOrigins)
    bridge.installLegacyLearning(this, config)
    // Last on purpose: it must be the outermost WebSocket wrapper to see every outbound theme save
    // (see dashboardThemeSocketJs). Under Follow nothing is installed.
    if (forcedThemeDark != null) runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(
                ExternalAuthProtocol.dashboardThemeSocketJs(forcedThemeDark, config.haEffectiveUrl, documentStartOrigins),
                documentStartOrigins,
            )
        }
    }.onFailure { Log.w(TAG, "dashboard theme cannot beat a theme saved in Home Assistant", it) }
    try {
        bridge.installListeners(this, config)
        addDocumentStartScript(DashboardLaunchHandoff.start, documentStartOrigins)
    } catch (error: Throwable) {
        runCatching { destroy() }
        throw ExternalV2BridgeUnavailable(error)
    }
    // Only a captured observer reads its assets. Its access-only collector leaves the
    // WebSocket and the outermost theme wrapper above untouched, even after frontend discovery.
    bridge.installLearningScripts(this, config)
}

/** What shows behind a page that has not painted yet. */
internal fun dashboardBackground(forcedDark: Boolean?): Int =
    if (forcedDark == false) android.graphics.Color.rgb(250, 250, 250) else DashboardActivity.BG_DARK

/**
 * Give this surface's pages the panel's own words for a notification card: the page it shows now and every
 * later one. Called once the translated text is loaded, because reading it takes seconds on a slow panel and
 * the page must not wait for words it needs only when a notification arrives.
 */
internal fun DashboardSurface.installNotificationLabels(strings: io.panelassistant.android.i18n.Strings, config: Config) {
    val labels = org.json.JSONObject().apply {
        put("lang", strings.requestedLocale)
        listOf("reminder", "image", "live", "not_live", "close", "dismiss", "time_sensitive", "critical", "no_camera").forEach {
            put(it, strings.get("dashboard.notification.$it"))
        }
    }
    val script = "if(window.top===window){window.__panelNotificationStrings=$labels;}"
    runCatching {
        if (supports(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            addDocumentStartScript(script, dashboardDocumentStartOrigins(config.haEffectiveUrl, allowHttpsUpgrade = !HaConnectionRoutes.hasLearned(config)))
            evaluate(script, null)
        }
    }.onFailure { Log.w(TAG, "notification labels unavailable", it) }
}

/**
 * The dashboard's DEFAULT colour scheme, by Android tier (a theme picked inside HA always wins —
 * WEB_THEME_DARKENING_ONLY never darkens a page that pinned a light theme):
 *  - 13+: nothing to do — the WebView derives prefers-color-scheme from the app theme, which is
 *    FOLLOW_SYSTEM, so the OS setting drives it live (uiMode arrives via onConfigurationChanged).
 *  - 10..12: a system dark/light setting exists but old WebViews don't follow the app theme — mirror
 *    the CURRENT system uiMode into the force-dark flag (re-applied on every uiMode change below).
 *  - 9-: no system setting exists — the panel's `dark_mode` config (Display card) decides.
 */
internal fun Context.applyDashboardForceDark(
    w: WebView,
    forcedDark: Boolean? = DashboardTheme.forcedDark(Config(this).dashboardThemeEffective),
) = runCatching {
    if (android.os.Build.VERSION.SDK_INT >= 33) return@runCatching
    val dark = forcedDark ?: if (android.os.Build.VERSION.SDK_INT >= 29) {
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    } else {
        Config(this).darkMode
    }
    if (webViewFeatureSupported(androidx.webkit.WebViewFeature.FORCE_DARK)) {
        @Suppress("DEPRECATION")
        androidx.webkit.WebSettingsCompat.setForceDark(
            w.settings,
            if (dark) androidx.webkit.WebSettingsCompat.FORCE_DARK_ON else androidx.webkit.WebSettingsCompat.FORCE_DARK_OFF,
        )
    }
    if (dark && webViewFeatureSupported(androidx.webkit.WebViewFeature.FORCE_DARK_STRATEGY)) {
        @Suppress("DEPRECATION")
        androidx.webkit.WebSettingsCompat.setForceDarkStrategy(
            w.settings, androidx.webkit.WebSettingsCompat.DARK_STRATEGY_WEB_THEME_DARKENING_ONLY,
        )
    }
}

/** The dashboard's DevTools socket, the system WebView's and the bundled engine's alike. Main thread. */
internal fun setDashboardDebugging(enabled: Boolean) {
    WebView.setWebContentsDebuggingEnabled(enabled)
    DashboardEngine.bundled?.setDebugging(enabled)
}

internal fun updateDashboardWebViewDebugging(
    config: Config,
    setDebugging: (Boolean) -> Unit = ::setDashboardDebugging,
) = RemoteDebugSecurityTransitionGate.withLock {
    setDebugging(config.networkAdbEnabled)
}

/** The document-start script that answers dashboard pages' media requests as the panel can. */
internal const val PAGE_MEDIA_ASSET = "page-media.js"
internal const val PAGE_MICROPHONE_STATE = "__panelMicrophoneState"

/** The owner's microphone mute as the page script reads it when a document starts. */
internal class PageMicrophoneState(private val muted: () -> Boolean) {
    @android.webkit.JavascriptInterface
    fun muted(): Boolean = muted.invoke()
}

/** Holds every audio track of the page silent, or lets them speak again, after the owner's mute changed. */
internal fun pageMicrophoneMuteJs(muted: Boolean): String =
    "window.__panelMicrophone&&window.__panelMicrophone.setMuted($muted)"

/** The system WebView's capture request; equal to another wrapper of the same request. */
internal data class WebViewCaptureRequest(private val request: PermissionRequest) : CaptureRequest {
    override val origin: String get() = request.origin.toString()
    override val resources: Array<String> get() = request.resources
    override fun grant(resources: Array<String>) = request.grant(resources)
    override fun deny() = request.deny()
}

/**
 * The capture resources a page's request may be granted: all it asked for, or nothing.
 *
 * Nothing in part, because the WebView cannot grant part of a request: `PermissionRequest.grant` with
 * fewer resources than were asked for denies the whole request. Granting the microphone alone to a
 * request for the microphone and the camera would pause the wake word for a page that is then refused.
 * Such a request is refused at once instead, and the page's own script (`page-media.js`) asks again
 * for the microphone alone.
 *
 * Camera capture needs a Home Assistant page and Android's permission here. Whether the owner's Camera
 * setting is on and the camera is free is decided afterwards by the panel's one camera owner, because the
 * LIMITED HALs on these panels cannot share the device: while a page has it, the owner opens nothing.
 *
 * Microphone capture needs three things here. The owner's setting, because provisioning grants
 * `RECORD_AUDIO` to every panel and a granted permission is therefore not a decision anybody made about
 * this page. A Home Assistant page: the dashboard is curated, and a site it links to or embeds is not.
 * And the permission itself, which an owner who wants the microphone off can take away. Whether the
 * microphone is free is decided afterwards, by [DashboardPageCapture], because the wake word steps
 * aside for an admitted page. A resource this build does not understand is never granted.
 */
internal fun webViewCaptureGrants(
    requested: Array<String>,
    permissionHeld: (String) -> Boolean,
    fromHomeAssistant: Boolean,
    webViewCaptureAllowed: () -> Boolean,
    /** The owner's microphone mute is on and this page does not run the script that holds it silent. */
    muteUnenforceable: () -> Boolean,
): Array<String> {
    val grantable = requested.isNotEmpty() && requested.all { resource ->
        when (resource) {
            PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                fromHomeAssistant && webViewCaptureAllowed() && permissionHeld(Manifest.permission.RECORD_AUDIO) &&
                    !muteUnenforceable()
            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> fromHomeAssistant && permissionHeld(Manifest.permission.CAMERA)
            else -> false
        }
    }
    return if (grantable) requested.copyOf() else emptyArray()
}

/**
 * Pull-to-refresh that only arms for a drag beginning at the very top edge of the screen — a pull in
 * from the bezel. SwipeRefreshLayout's stock gate asks whether the child can scroll up, but the HA
 * frontend scrolls *inside* the page, so the WebView always reports "at the top" and every downward
 * drag on the dashboard (scrolling a view, dragging a slider card) would start the gesture (#29).
 * Gating on the gesture's origin makes scroll position irrelevant: a drag whose initial touch lands
 * below the edge band is never intercepted, so the content underneath sees it untouched.
 */
internal class EdgePullRefreshLayout(
    context: Context,
    /** The `edge_top` gesture's effective action, read at each DOWN: [PanelGestures.NONE] never arms the pull. */
    private val topAction: () -> String,
) : SwipeRefreshLayout(context) {
    private val edgePx = (EDGE_BAND_DP * resources.displayMetrics.density).toInt()
    private var armed = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) armed = topPullArms(ev.y, edgePx, topAction())
        return armed && super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean = armed && super.onTouchEvent(ev)

    companion object {
        // Wide enough that a quick bezel swipe's first sampled touch still lands inside it; narrow
        // enough that a drag starting on dashboard content (HA's header alone is ~56dp) never does.
        const val EDGE_BAND_DP = 24
    }
}

/** Whether a DOWN at [y] arms the top-edge pull: inside the band, and only while `edge_top` does something. */
internal fun topPullArms(y: Float, edgePx: Int, action: String): Boolean = y <= edgePx && action != PanelGestures.NONE

/** A reload keeps the spinner until the page settles. Other actions dismiss it immediately. */
internal fun topPullRefreshed(
    action: String,
    reload: () -> Unit,
    stopSpinner: () -> Unit,
    dispatch: (trigger: String, action: String) -> Unit,
) {
    if (action == PanelGestures.RELOAD) return reload()
    stopSpinner()
    dispatch(PanelGestures.EDGE_TOP, action)
}

/**
 * Root container that detects the soft-navbar swipe-reveal gesture IN-PROCESS while the built-in
 * renderer is foreground — replacing [io.panelassistant.android.control.NavbarController]'s bottom
 * overlay strip, which consumed every touch in its 48dp band and made the dashboard's bottom edge
 * tap-dead (root `input tap` re-injection) or tap-dropping (no root). Qualification is by the gesture's
 * ORIGIN in a bottom edge band, never by content-scroll state — the same principle as
 * [EdgePullRefreshLayout] at the top edge. A gesture that never crosses the upward-travel threshold is
 * NEVER intercepted, so taps and scrolls reach the WebView untouched with zero latency.
 *
 * The same container recognises the configurable gestures ([PanelGestureRecognizer]: side edges, two
 * fingers, held corners) on the same terms: nothing is taken until a bound trigger is recognised, and then
 * the page sees a touchcancel. The bottom-edge swipe stays fixed and is checked first.
 */
internal class DashboardGestureFrame(
    context: Context,
    private val enabled: () -> Boolean,
    private val onSwipeUp: () -> Unit,
    onShowBar: () -> Unit,
    /** The screen is on: configurable gestures act only then. Read at each DOWN and when a hold runs out. */
    private val gesturesEnabled: () -> Boolean,
    action: (String) -> String,
    onGesture: (trigger: String, action: String) -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val detector = BottomSwipeDetector(
        bandPx = BottomSwipeDetector.BAND_DP * density,
        minTravelPx = BottomSwipeDetector.MIN_TRAVEL_DP * density,
    )
    private val gestures = PanelGestureRecognizer(dashboardGestureMetrics(context, density), action, onGesture)
    private var holdTick: Runnable? = null
    private var stolen = false

    /** The way to the bar for a switch or a screen reader, which cannot swipe. It draws nothing and lies under
     *  the page, so touches never reach it. */
    private val showBar = View(context).apply {
        exposeAsButton(this, R.string.nav_show, onShowBar)
    }

    init {
        addView(showBar, LayoutParams(LayoutParams.MATCH_PARENT, (BottomSwipeDetector.BAND_DP * density).toInt(), Gravity.BOTTOM))
    }

    override fun addChildrenForAccessibility(outChildren: ArrayList<View>) {
        super.addChildrenForAccessibility(outChildren)
        if (!enabled()) outChildren.remove(showBar)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { stolen = false; detector.onDown(ev.x, ev.y, height, enabled()) }
            MotionEvent.ACTION_POINTER_DOWN -> detector.abort() // a pinch on a bottom-band card is not a reveal
            MotionEvent.ACTION_MOVE -> if (detector.onMove(ev.x, ev.y)) {
                stolen = true
                gestures.abort()
                cancelHold()
                onSwipeUp()
                return true // steal: the framework CANCELs the child chain (page sees a normal touchcancel)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> detector.abort()
        }
        val down = ev.actionMasked == MotionEvent.ACTION_DOWN
        val take = gestures.onTouch(PanelTouch.of(ev), width, height, enabled = down && gesturesEnabled())
        if (down) {
            cancelHold()
            if (gestures.holdArmed) armHold(gestures.holdSeq)
        } else if (!gestures.holdArmed) {
            cancelHold()
        }
        if (take) {
            stolen = true
            cancelHold()
            return true
        }
        return false
    }

    /** After a steal, consume the remainder of the gesture so the stream stays with us. */
    override fun onTouchEvent(ev: MotionEvent): Boolean = stolen

    /** WebView content (slider/map cards handling their own drag) calls this to stop us intercepting;
     *  honour it for everything EXCEPT an edge-origin gesture we're still tracking, so page content can't
     *  defeat the reveal (the DrawerLayout edge-swipe precedent). A gesture candidate is held the same way. */
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept && (detector.tracking || gestures.tracking)) return
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    /** A still finger sends no events, so a corner hold is timed here; the next event then takes the stream. */
    private fun armHold(seq: Long) {
        val tick = Runnable { gestures.onHoldElapsed(seq, gesturesEnabled()) }
        holdTick = tick
        postDelayed(tick, PanelGestureRecognizer.CORNER_HOLD_MS)
    }

    private fun cancelHold() {
        holdTick?.let(::removeCallbacks)
        holdTick = null
    }
}

/**
 * The recogniser's thresholds, each from an existing constant or Android's own: the edge band is the top
 * pull's ([EdgePullRefreshLayout.EDGE_BAND_DP]); edge and two-finger travel are the bottom swipe's
 * ([BottomSwipeDetector.MIN_TRAVEL_DP]); corners are the bottom band's square ([BottomSwipeDetector.BAND_DP],
 * the 48 dp the kiosk unlock corner also uses); stillness is the platform touch slop; a second finger belongs
 * to the gesture within the double-tap timeout, a tap ends within the long-press timeout, and two taps pair
 * within the double-tap timeout; a corner hold is [PanelGestureRecognizer.CORNER_HOLD_MS].
 */
private fun dashboardGestureMetrics(context: Context, density: Float): PanelGestureRecognizer.Metrics =
    PanelGestureRecognizer.Metrics(
        edgeBandPx = EdgePullRefreshLayout.EDGE_BAND_DP * density,
        edgeTravelPx = BottomSwipeDetector.MIN_TRAVEL_DP * density,
        cornerPx = BottomSwipeDetector.BAND_DP * density,
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        twoFingerTravelPx = BottomSwipeDetector.MIN_TRAVEL_DP * density,
        secondPointerMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
        doubleTapMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
        tapMs = ViewConfiguration.getLongPressTimeout().toLong(),
        holdMs = PanelGestureRecognizer.CORNER_HOLD_MS,
    )
