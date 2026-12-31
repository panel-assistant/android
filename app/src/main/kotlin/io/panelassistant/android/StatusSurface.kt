package io.panelassistant.android

import io.panelassistant.android.control.BottomSwipeDetector
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.OwnScreenForeground
import io.panelassistant.android.control.exposeAsButton
import io.panelassistant.android.util.DashboardTheme
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import java.util.ArrayList

/**
 * The Panel Assistant lock-up on the panel's own background, for a screen that is not a [Notice] (the
 * admin launcher). Light name on a dark background, dark name on a light one.
 */
internal fun statusBrandMark(activity: Activity, dark: Boolean): ImageView = ImageView(activity).apply {
    setImageDrawable(brandWordmark(activity, night = dark))
    adjustViewBounds = true
    scaleType = ImageView.ScaleType.FIT_CENTER
    contentDescription = activity.getString(R.string.wordmark_description)
}

/**
 * True when this frame is already the installed content view.
 *
 * `setContentView` removes every child of the content parent before adding the new one, so handing it
 * the same root again detaches and reattaches the whole hierarchy — including the brand row this frame
 * exists to hold still. Keeping the instance is not enough on its own; the install has to be skipped too.
 */
internal fun statusSurfaceAlreadyInstalled(currentRoot: View?, surfaceRoot: View): Boolean =
    currentRoot === surfaceRoot && surfaceRoot.parent != null

/**
 * The full-screen form of the [Notice]: every screen Panel Assistant shows in place of the dashboard is
 * one Notice card centred on the panel's own background.
 *
 * The card sits at the top of the panel, so the brand row never moves when a phase changes height.
 *
 * A wall panel has no title bar, no address bar and no window chrome, so a screen that opens with a
 * sentence about Home Assistant reads as Home Assistant's — including when what it reports is Panel
 * Assistant's own decision to stop, wait or hold. The card's brand row names who is speaking.
 *
 * A screen keeps ONE instance and calls [setBody] on each phase: the brand row is never rebuilt, so the
 * mark and the version are not torn down and redrawn on a screen whose only change was a line of text.
 * The card scrolls rather than clips, so an unforeseen string, a large font scale or a small panel never
 * puts an action off the screen.
 */
internal class StatusSurface(
    activity: Activity,
    /** Resolved by [statusSurfaceDark] — do not re-derive a theme per screen. */
    val dark: Boolean,
) {
    val geometry: StatusSurfaceGeometry = geometryFor(activity)
    val notice: Notice = Notice(activity, backdropDark = dark, form = NoticeForm.FULL_SCREEN)

    /** The scroll containment, so a phase taller than the panel scrolls rather than clips. */
    val scroll: ScrollView = ScrollView(activity).apply {
        isFillViewport = true
        addView(
            FrameLayout(activity).apply {
                val margin = notice.px(Notice.MARGIN)
                setPadding(0, margin, 0, margin)
                // Top, not centred: a centred card moved its brand row every time a phase changed height,
                // and the mark holding still across phases is what this frame is for.
                addView(notice.view, FrameLayout.LayoutParams(notice.widthPx, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            },
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    /** The view to hand to `setSwipeContentView`. It reveals the navbar on a bottom-edge swipe and exposes
     *  the accessible "show navigation bar" button, as the dashboard's root does: while any of this app's own
     *  screens is in front the navbar's overlay strip is withdrawn. */
    val root: NavbarSwipeFrame = NavbarSwipeFrame(activity).apply {
        setBackgroundColor(android.graphics.Color.parseColor(statusPalette(dark).background))
        addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    /**
     * Replace the slots for a new phase. A new phase is different content, not a continuation, so it
     * starts at the top: keeping the previous offset dropped a reader into the middle of a replacement.
     */
    fun setBody(pill: CharSequence, vararg rows: View?) {
        scroll.scrollTo(0, 0)
        notice.setPill(pill)
        notice.setBody(*rows)
    }

    /** Append the panel's running state to the version under the name. */
    fun setBrandCaption(suffix: String) = notice.setCaption(suffix)

    companion object {
        fun geometryFor(activity: Activity): StatusSurfaceGeometry {
            val dm = activity.resources.displayMetrics
            return StatusSurfaceGeometry(dm.widthPixels, dm.heightPixels, dm.density)
        }

        /** The single theme decision, so no screen re-derives one of its own. */
        fun darkFor(activity: Activity, config: Config): Boolean = statusSurfaceDark(
            // Resolved, never the raw package: blank means Auto, which is the built-in renderer too.
            // Effective, so an Ambient panel's native screens follow the room exactly as its dashboard does.
            forcedDark = DashboardTheme.forcedDark(config.dashboardThemeEffective).takeIf {
                RendererResolver.isBuiltinSelection(config.dashboardPackage, activity.packageName)
            },
            configuredDark = config.dashboardThemeDark,
            systemDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES,
            storedDark = config.darkMode,
            sdkInt = android.os.Build.VERSION.SDK_INT,
        )
    }
}

/**
 * Shared root frame for this app's own screens: [BottomSwipeDetector] on the same terms as under the
 * dashboard WebView, so a bottom-edge swipe-up reveals the navbar while navbar mode is Swipe reveal,
 * plus the accessible "show navigation bar" button for a switch or screen reader.
 *
 * A press, long press, or horizontal/downward drag in the bottom band is never intercepted, so the
 * screen's buttons and scrolling are untouched. Only an upward swipe is taken. When no child consumes
 * `ACTION_DOWN` in the bottom band (empty margin or padding at the bottom of a screen), the frame holds
 * the gesture in [onTouchEvent] so an upward swipe from empty space still opens the bar.
 */
internal class NavbarSwipeFrame(
    context: Context,
    private val enabled: () -> Boolean = { BuiltinDashboard.navbarSwipeEnabled },
    private val onSwipeUp: () -> Unit = { BuiltinDashboard.requestNavbarReveal() },
    onShowBar: () -> Unit = { BuiltinDashboard.requestNavbarReveal(accessible = true) },
) : FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val detector = BottomSwipeDetector(
        bandPx = BottomSwipeDetector.BAND_DP * density,
        minTravelPx = BottomSwipeDetector.MIN_TRAVEL_DP * density,
    )
    private var stolen = false

    /** The way to the bar for a switch or a screen reader, which cannot swipe. It draws nothing and lies
     *  under the screen's content, so touches never reach it. */
    private val showBar = View(context).apply {
        exposeAsButton(this, R.string.nav_show, onShowBar)
    }

    init {
        addView(
            showBar,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                (BottomSwipeDetector.BAND_DP * density).toInt(),
                Gravity.BOTTOM,
            ),
        )
    }

    override fun addChildrenForAccessibility(outChildren: ArrayList<View>) {
        super.addChildrenForAccessibility(outChildren)
        if (!enabled() || hasSwipeAncestor()) outChildren.remove(showBar)
    }

    private fun hasSwipeAncestor(): Boolean {
        var p = parent
        while (p is View) {
            if (p is DashboardGestureFrame || p is NavbarSwipeFrame) return true
            p = p.parent
        }
        return false
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stolen = false
                detector.onDown(ev.x, ev.y, height, enabled())
            }
            MotionEvent.ACTION_POINTER_DOWN -> detector.abort()
            MotionEvent.ACTION_MOVE -> if (detector.onMove(ev.x, ev.y)) {
                stolen = true
                onSwipeUp()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> detector.abort()
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (stolen) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                detector.abort()
                stolen = false
            }
            return true
        }
        if (detector.tracking) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> return true
                MotionEvent.ACTION_POINTER_DOWN -> detector.abort()
                MotionEvent.ACTION_MOVE -> if (detector.onMove(ev.x, ev.y)) {
                    stolen = true
                    onSwipeUp()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> detector.abort()
            }
            return true
        }
        return super.onTouchEvent(ev)
    }

    /** A ScrollView or WebView asks not to be intercepted once it scrolls; an edge swipe being tracked still wins. */
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept && detector.tracking) return
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }
}

/**
 * Install [content] as this activity's root view inside [NavbarSwipeFrame] unless [content] is already
 * a [NavbarSwipeFrame] or the dashboard's own [DashboardGestureFrame]. Every screen-showing activity in
 * the manifest installs its UI through this so no screen can lose bottom-edge swipe or accessibility reveal.
 */
internal fun Activity.setSwipeContentView(content: View) {
    val root = if (content is NavbarSwipeFrame || content is DashboardGestureFrame) content
    else NavbarSwipeFrame(this).apply {
        addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }
    setContentView(root)
}

/**
 * Track every screen-showing activity in this process for [OwnScreenForeground] so the navbar's overlay
 * strip is withdrawn whenever an own screen is in front and returns when another app, Android dialog,
 * or file picker takes the front. [DashboardActivity] publishes via [BuiltinDashboard.foreground] (which
 * also tracks API 29+ translucent Overview); [CompanionHomeReturnActivity] is a headless trampoline.
 */
internal fun watchAppScreenActivities(app: Application) {
    app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (tracksOwnScreen(activity) && resumeOwnsAdmissionVisibility(android.os.Build.VERSION.SDK_INT)) {
                OwnScreenForeground.setActivityInFront(activity, true)
            }
        }

        override fun onActivityPaused(activity: Activity) {
            if (tracksOwnScreen(activity)) OwnScreenForeground.setActivityInFront(activity, false)
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (tracksOwnScreen(activity)) OwnScreenForeground.setActivityInFront(activity, false)
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    })
}

private fun tracksOwnScreen(activity: Activity): Boolean =
    activity !is DashboardActivity && activity !is CompanionHomeReturnActivity
