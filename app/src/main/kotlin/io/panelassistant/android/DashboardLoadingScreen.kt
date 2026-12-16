package io.panelassistant.android

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.panelassistant.android.control.BuiltinDashboard
import kotlin.math.roundToInt

/** A single surface from admission through the first drawable dashboard frame. */
internal class DashboardLoadingScreen(activity: Activity, config: Config) : FrameLayout(activity) {
    private val dark = StatusSurface.darkFor(activity, config)
    private val colours = if (dark) PanelTokens.Notice.DARK else PanelTokens.Notice.LIGHT
    private val bloom = DashboardBloom(activity, dark).also { addView(it) }
    private val room = label().apply { text = config.friendlyName }
    private val status = label(2).apply {
        typeface = PanelFont.medium(context)
        setTextColor(colours.text)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setText(R.string.preparing_dashboard)
    }
    private val advice = label(4).apply {
        setText(R.string.dashboard_connection_advice)
        visibility = GONE
    }
    private val footer = label().apply { setText(R.string.dashboard_powered_by) }
    private var connected = false
    private val slow = Runnable { advice.visibility = VISIBLE }
    private val timeout = Runnable { dismiss() }

    init {
        isClickable = true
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

    fun screenChanged(awake: Boolean) = bloom.motion(awake)

    fun opening(awake: Boolean) {
        cancelWait()
        animate().cancel()
        alpha = 1f
        bloom.motion(awake)
        // Never trap a user behind the artwork if Home Assistant subsequently offers recovery actions.
        setOnClickListener { dismiss() }
        connected = false
        stage(1, R.string.dashboard_opening_home)
        // Compare this load with the panel's own load-to-connected history. No estimate on first use.
        val perf = BuiltinDashboard.rendererPerf(SystemClock.elapsedRealtime())
        val typical = perf.warmTtiMedianMs.takeIf { it > 0 } ?: perf.coldTtiMs
        if (typical > 0) postDelayed(slow, typical)
        // An old or custom frontend may never send frontend/loaded, even after connecting.
        postDelayed(timeout, DashboardRendererPacer.INITIAL_HANDSHAKE_MS)
    }

    fun committed() {
        if (!connected) stage(2, R.string.dashboard_connecting_home)
    }

    fun connected() {
        connected = true
        removeCallbacks(slow)
        advice.visibility = GONE
        stage(3, R.string.loading_dashboard)
    }

    private fun stage(index: Int, message: Int) {
        bloom.stage(index, connected)
        status.setText(message)
    }

    fun reveal() {
        cancelWait()
        bloom.motion(false)
        if (!ValueAnimator.areAnimatorsEnabled()) return dismiss()
        animate().alpha(0f).setDuration(resources.getInteger(android.R.integer.config_shortAnimTime).toLong())
            .withEndAction { dismiss() }.start()
    }

    fun dismiss() {
        (parent as? ViewGroup)?.removeView(this)
    }

    private fun cancelWait() {
        removeCallbacks(slow)
        removeCallbacks(timeout)
        advice.visibility = GONE
    }

    override fun onDetachedFromWindow() {
        cancelWait()
        animate().cancel()
        super.onDetachedFromWindow()
    }

    // The approved layout uses hundredths of the shorter edge. Reserve the measured copy and footer
    // before sizing the artwork, so large text and a slow connection can borrow space from the flower.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val unit = minOf(w, h) / 100f
        val waiting = advice.visibility == VISIBLE
        val desired = when {
            waiting -> 37.4f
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
        status.size(if (waiting) 4.6f else 5.1f)
        if (waiting) advice.size(3.52f)
        val remaining = h - footer.measuredHeight - 10 * unit - if (wide) 0 else copyHeight() + gap()
        val size = minOf(desired * unit, remaining).roundToInt().coerceAtLeast(0)
        val spec = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        bloom.measure(spec, spec)
    }

    // Landscape needs space for the flower, gutter and text column. Stack on near-square panels.
    private val wide get() = measuredWidth >= (62.7f + 9f + 80f) * unit
    private val unit get() = minOf(measuredWidth, measuredHeight) / 100f
    private fun gap() = (unit * when {
        advice.visibility == VISIBLE -> 2
        measuredWidth > measuredHeight -> 5
        measuredHeight > measuredWidth -> 4
        else -> 1
    }).roundToInt()

    private fun lineGap() = (unit * if (advice.visibility == VISIBLE) 1.25f else 1.45f).roundToInt()
    private fun copyHeight() = room.measuredHeight + lineGap() + status.measuredHeight +
        if (advice.visibility == VISIBLE) lineGap() + advice.measuredHeight else 0

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        fun View.place(x: Int, y: Int) = layout(x, y, x + measuredWidth, y + measuredHeight)
        val footY = height - (5 * unit).roundToInt() - footer.measuredHeight
        footer.place((width - footer.measuredWidth) / 2, footY)
        val side = bloom.measuredWidth
        val x = (width - side - if (wide) gap() + room.measuredWidth else 0) / 2
        val group = if (wide) maxOf(side, copyHeight()) else side + gap() + copyHeight()
        val centre = minOf(height / 2 - if (wide) 0 else (3 * unit).roundToInt(), footY - group / 2 - lineGap())
        bloom.place(x, centre - (if (wide) side else group) / 2)
        val textX = if (wide) bloom.right + gap() else (width - room.measuredWidth) / 2
        room.place(textX, if (wide) centre - copyHeight() / 2 else bloom.bottom + gap())
        status.place(textX, room.bottom + lineGap())
        if (advice.visibility == VISIBLE) advice.place(textX, status.bottom + lineGap())
    }

    companion object {
        const val LAUNCH_PENDING =
            "!!document.getElementById('ha-launch-screen') && !document.querySelector('#ha-launch-screen button')"
    }
}
