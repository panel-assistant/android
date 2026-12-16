package io.panelassistant.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import android.widget.FrameLayout

/** The fixed mark, the petals and the current segment have independent display lists. */
internal class DashboardBloom(context: Context, dark: Boolean) : FrameLayout(context) {
    private val colours = if (dark) PanelTokens.Bloom.DARK else PanelTokens.Bloom.LIGHT
    private val accent = (if (dark) PanelTokens.Notice.DARK else PanelTokens.Notice.LIGHT).accent
    private val mark = requireNotNull(context.getDrawable(R.drawable.dashboard_bloom_mark))
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.6f
        strokeCap = Paint.Cap.ROUND
    }
    private var current = 0
    private var moving = true
    private var visible = false

    private val petals = object : View(context) {
        private val layers = with(colours) {
            arrayOf(
                Petals(98f, 24, 0f, 10f, violetRoot, violetTip),
                Petals(88f, 24, 7.5f, 11f, blueRoot, blueTip),
                Petals(78f, 20, 1f, 11f, cyanRoot, cyanTip),
                Petals(68f, 16, 10f, 10f, mintRoot, mintTip),
            )
        }

        override fun onDraw(canvas: Canvas) {
            canvas.centre()
            for (layer in layers) layer.draw(canvas)
        }
    }
    private val activeArc = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            canvas.centre()
            canvas.segment(current, accent)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setWillNotDraw(false)
        addView(petals)
        addView(activeArc)
    }

    fun stage(index: Int, connected: Boolean) {
        if (current == index) return
        if (!connected && current > index) settle()
        current = index
        // Leave startup and the handshake free of motion. Bloom once when Home Assistant connects.
        if (connected && visible && moving && isHardwareAccelerated && ValueAnimator.areAnimatorsEnabled()) {
            val duration = resources.getInteger(android.R.integer.config_shortAnimTime).toLong()
            petals.rotation = -2f
            petals.alpha = .64f
            activeArc.alpha = .32f
            petals.animate().rotation(0f).alpha(1f).setDuration(duration).withLayer().start()
            activeArc.animate().alpha(1f).setDuration(duration).start()
        }
        activeArc.invalidate()
        invalidate()
    }

    // Artboard diameter 220 includes the rounded stroke at radius 107.
    private fun Canvas.centre() {
        translate(this@DashboardBloom.width / 2f, this@DashboardBloom.height / 2f)
        val scale = this@DashboardBloom.width / 220f
        scale(scale, scale)
    }

    private fun Canvas.segment(index: Int, colour: Int) {
        stroke.color = colour
        drawArc(-107f, -107f, 107f, 107f, -86f + 90f * index, 82f, false, stroke)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.centre()
        for (i in 0..3) if (i != current) canvas.segment(i, if (i < current) accent else colours.track)
        canvas.translate(-24.5f, -24.5f)
        mark.setBounds(0, 0, 49, 49)
        mark.draw(canvas)
        canvas.restore()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (!visible) settle()
    }

    fun motion(enabled: Boolean) {
        moving = enabled
        if (!enabled) settle()
    }

    private fun settle() {
        petals.animate().cancel()
        activeArc.animate().cancel()
        petals.alpha = 1f
        petals.rotation = 0f
        activeArc.alpha = 1f
    }

    override fun onDetachedFromWindow() {
        settle()
        super.onDetachedFromWindow()
    }

    /** One reusable curved petal per layer. At radius 54 even the corners of the 49-unit
     * mark retain more than a quarter of its height in clear space. */
    private class Petals(
        radius: Float, private val count: Int, private val offset: Float, width: Float, root: Int, tip: Int,
    ) {
        private val path = Path().apply {
            val length = radius - 54f
            val skew = minOf(length * .12f, 5f)
            moveTo(0f, -54f)
            cubicTo(-width, -54f - length * .36f, -width + skew, -radius, skew, -radius)
            cubicTo(width + skew, -radius, width, -54f - length * .34f, 0f, -54f)
            close()
        }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(-width, -54f, 0f, -radius, root, tip, Shader.TileMode.CLAMP)
            alpha = 230
        }

        fun draw(canvas: Canvas) {
            canvas.save()
            canvas.rotate(offset)
            repeat(count) {
                canvas.drawPath(path, paint)
                canvas.rotate(360f / count)
            }
            canvas.restore()
        }
    }
}
