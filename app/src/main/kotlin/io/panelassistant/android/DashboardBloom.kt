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

/**
 * The Home Assistant mark in its flower. While a dashboard loads, a soft highlight steps from petal to petal.
 * Each step only turns a cached layer, a few frames a second: every frame drawn here also draws the page
 * underneath, and a continuous animation delayed the first card by seconds on slow panels.
 */
internal class DashboardBloom(context: Context, dark: Boolean) : FrameLayout(context) {
    private val colours = if (dark) PanelTokens.Bloom.DARK else PanelTokens.Bloom.LIGHT
    private val mark = requireNotNull(context.getDrawable(R.drawable.dashboard_bloom_mark))
    private var moving = true
    private var visible = false

    private val petals = object : View(context) {
        private val layers = with(colours) {
            arrayOf(
                Petals(OUTER, OUTER_COUNT, 0f, OUTER_WIDTH, violetRoot, violetTip),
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
    private val highlight = object : View(context) {
        private val petal = Petals(OUTER, OUTER_COUNT, 0f, OUTER_WIDTH, colours.mintTip, colours.mintTip)

        override fun onDraw(canvas: Canvas) {
            canvas.centre()
            petal.draw(canvas, HIGHLIGHT_ALPHAS)
        }
    }
    private val step = object : Runnable {
        override fun run() {
            highlight.rotation = (highlight.rotation + 360f / OUTER_COUNT) % 360f
            postDelayed(this, STEP_MS)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setWillNotDraw(false)
        petals.setLayerType(LAYER_TYPE_HARDWARE, null)
        highlight.setLayerType(LAYER_TYPE_HARDWARE, null)
        addView(petals)
        addView(highlight)
    }

    // Artboard diameter 220.
    private fun Canvas.centre() {
        translate(this@DashboardBloom.width / 2f, this@DashboardBloom.height / 2f)
        val scale = this@DashboardBloom.width / 220f
        scale(scale, scale)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.centre()
        canvas.translate(-24.5f, -24.5f)
        mark.setBounds(0, 0, 49, 49)
        mark.draw(canvas)
        canvas.restore()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        animateIfShown()
    }

    fun motion(enabled: Boolean) {
        moving = enabled
        animateIfShown()
    }

    private fun animateIfShown() {
        removeCallbacks(step)
        if (moving && visible && ValueAnimator.areAnimatorsEnabled()) postDelayed(step, STEP_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(step)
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

        /** Every petal, or with [alphas] only the first petals, each at its own strength. */
        fun draw(canvas: Canvas, alphas: IntArray? = null) {
            canvas.save()
            canvas.rotate(offset)
            repeat(alphas?.size ?: count) { index ->
                if (alphas != null) paint.alpha = alphas[index]
                canvas.drawPath(path, paint)
                canvas.rotate(360f / count)
            }
            canvas.restore()
        }
    }

    private companion object {
        const val OUTER = 98f
        const val OUTER_WIDTH = 10f
        const val OUTER_COUNT = 24
        const val STEP_MS = 250L
        val HIGHLIGHT_ALPHAS = intArrayOf(30, 70, 120, 150, 120, 70, 30)
    }
}
