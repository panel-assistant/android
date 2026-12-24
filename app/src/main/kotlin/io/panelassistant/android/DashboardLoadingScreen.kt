package io.panelassistant.android

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.panelassistant.android.control.BuiltinDashboard
import kotlin.math.roundToInt

/** What stands over the page from the start of a load until the page can draw. */
internal abstract class DashboardCover(context: Context) : FrameLayout(context) {
    private val timeout = Runnable { dismiss() }
    private var revealing = false
    /** This load repeats one that never connected, so what it says has been read out already. */
    var retrying = false

    init {
        isClickable = true
    }

    /** A load started under this cover. A second load before the page has drawn keeps the cover as it is. */
    open fun opening(awake: Boolean) {
        removeCallbacks(timeout)
        if (revealing) {
            revealing = false
            animate().cancel()
            alpha = 1f
        }
        // Never trap a user behind the cover if Home Assistant subsequently offers recovery actions.
        setOnClickListener { dismiss() }
        // An old or custom frontend may never send frontend/loaded, even after connecting.
        postDelayed(timeout, DashboardRendererPacer.INITIAL_HANDSHAKE_MS)
    }

    open fun connected() = Unit

    open fun screenChanged(awake: Boolean) = Unit

    open fun reveal() {
        removeCallbacks(timeout)
        if (!ValueAnimator.areAnimatorsEnabled()) return dismiss()
        revealing = true
        animate().alpha(0f).setDuration(resources.getInteger(android.R.integer.config_shortAnimTime).toLong())
            .withEndAction { if (revealing) dismiss() }.start()
    }

    fun dismiss() {
        (parent as? ViewGroup)?.removeView(this)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(timeout)
        animate().cancel()
        super.onDetachedFromWindow()
    }
}

/** The dashboard's own last frame, held while a page already on screen loads again. */
internal class DashboardHeldFrame(context: Context, frame: Bitmap) : DashboardCover(context) {
    init {
        background = BitmapDrawable(context.resources, frame)
        contentDescription = context.getString(R.string.loading_dashboard)
    }
}

/** Hand [done] a copy of [view] as it is on screen now, or null when there is nothing drawn to copy. */
internal fun copyDashboardFrame(activity: Activity, view: View?, done: (Bitmap?) -> Unit) {
    if (view == null || view.width <= 0 || view.height <= 0) return done(null)
    val at = IntArray(2).also(view::getLocationInWindow)
    try {
        val frame = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val area = Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        PixelCopy.request(activity.window, area, frame, { result ->
            done(frame.takeIf { result == PixelCopy.SUCCESS })
        }, Handler(Looper.getMainLooper()))
    } catch (error: IllegalArgumentException) {
        // The window has no surface while the screen is off, and nobody is watching it either.
        Log.i(DashboardActivity.TAG, "no dashboard frame to hold: ${error.message}")
        done(null)
    }
}

/** A single surface from admission through the first drawable dashboard frame. */
internal class DashboardLoadingScreen(activity: Activity, config: Config) : DashboardCover(activity) {
    private val dark = StatusSurface.darkFor(activity, config)
    private val colours = if (dark) PanelTokens.Notice.DARK else PanelTokens.Notice.LIGHT
    private val bloom = DashboardBloom(activity, dark).also { addView(it) }
    private val room = label().apply { text = config.friendlyName }
    private val status = label(2).apply {
        typeface = PanelFont.medium(context)
        setTextColor(colours.text)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setText(R.string.loading_dashboard)
    }
    // Always measured and placed, so showing it moves nothing else.
    private val advice = label(4).apply {
        setText(R.string.dashboard_connection_advice)
        visibility = INVISIBLE
    }
    private val footer = label().apply { setText(R.string.dashboard_powered_by) }
    private val slow = Runnable {
        advice.visibility = VISIBLE
        if (!retrying) advice.announceForAccessibility(advice.text)
    }

    init {
        setBackgroundColor(if (dark) Color.BLACK else Color.WHITE)
    }

    private fun label(lines: Int = 1) = TextView(context).apply {
        typeface = PanelFont.regular(context)
        setTextColor(colours.muted)
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        addView(this)
    }

    override fun screenChanged(awake: Boolean) = bloom.motion(awake)

    override fun opening(awake: Boolean) {
        super.opening(awake)
        bloom.motion(awake)
        removeCallbacks(slow)
        // Compare this load with the panel's own load-to-connected history. No estimate on first use.
        val perf = BuiltinDashboard.rendererPerf(SystemClock.elapsedRealtime())
        val typical = perf.warmTtiMedianMs.takeIf { it > 0 } ?: perf.coldTtiMs
        if (typical > 0) postDelayed(slow, typical)
    }

    override fun connected() {
        removeCallbacks(slow)
        advice.visibility = INVISIBLE
    }

    override fun reveal() {
        removeCallbacks(slow)
        bloom.motion(false)
        super.reveal()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(slow)
        super.onDetachedFromWindow()
    }

    // The approved layout uses hundredths of the shorter edge. The copy, the slow-connection advice and the
    // footer are measured before the artwork, so large text borrows space from the flower once, not mid-launch.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val desired = when {
            wide -> 62.7f
            h > w -> 63.8f
            else -> 53.9f
        }
        val copyWidth = if (wide) minOf(80 * unit, w - (desired + 9) * unit) else 94 * unit
        fun TextView.size(em: Float, width: Float = copyWidth) {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, em * unit * resources.configuration.fontScale)
            gravity = if (wide && this !== footer) Gravity.START else Gravity.CENTER
            measure(MeasureSpec.makeMeasureSpec(width.roundToInt(), MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
        }
        footer.size(3.1f, 94 * unit)
        room.size(3.8f)
        status.size(5.1f)
        advice.size(3.52f)
        val remaining = h - footer.measuredHeight - 10 * unit - if (wide) 0 else gap() + copyHeight() + adviceHeight()
        val size = minOf(desired * unit, remaining).roundToInt().coerceAtLeast(0)
        val spec = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        bloom.measure(spec, spec)
    }

    // Landscape needs space for the flower, gutter and text column. Stack on near-square panels.
    private val wide get() = measuredWidth >= (62.7f + 9f + 80f) * unit
    private val unit get() = minOf(measuredWidth, measuredHeight) / 100f
    private fun gap() = (unit * when {
        measuredWidth > measuredHeight -> 5
        measuredHeight > measuredWidth -> 4
        else -> 1
    }).roundToInt()

    private fun lineGap() = (unit * 1.45f).roundToInt()
    private fun copyHeight() = room.measuredHeight + lineGap() + status.measuredHeight
    private fun adviceHeight() = lineGap() + advice.measuredHeight

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        fun View.place(x: Int, y: Int) = layout(x, y, x + measuredWidth, y + measuredHeight)
        val footY = height - (5 * unit).roundToInt() - footer.measuredHeight
        footer.place((width - footer.measuredWidth) / 2, footY)
        val side = bloom.measuredWidth
        val x = (width - side - if (wide) gap() + room.measuredWidth else 0) / 2
        // Centre what is normally visible, moved up only as far as the advice needs.
        val group = if (wide) side else side + gap() + copyHeight()
        val reserve = if (wide) 0 else adviceHeight()
        val centre = height / 2 - if (wide) 0 else (3 * unit).roundToInt()
        bloom.place(x, minOf(centre - group / 2, footY - lineGap() - reserve - group))
        val textX = if (wide) bloom.right + gap() else (width - room.measuredWidth) / 2
        room.place(textX, if (wide) (bloom.top + bloom.bottom - copyHeight()) / 2 else bloom.bottom + gap())
        status.place(textX, room.bottom + lineGap())
        advice.place(textX, status.bottom + lineGap())
    }
}
