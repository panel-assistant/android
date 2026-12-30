package io.panelassistant.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * The Home Assistant mark in its flower. While a dashboard loads, four rings of petals turn, the innermost
 * fastest, so their bright patches start as one sector and wind into a spiral.
 * Each step only turns cached layers, four times a second: ten steps a second showed the dashboard about a second
 * later on a slow panel. The inner three rings move one petal at a time, so there only the bright patches seem to travel.
 */
internal class DashboardBloom(context: Context, dark: Boolean) : FrameLayout(context) {
    private val colours = if (dark) PanelTokens.Bloom.DARK else PanelTokens.Bloom.LIGHT
    private val mark = requireNotNull(context.getDrawable(R.drawable.dashboard_bloom_mark))
    private var moving = true
    private var visible = false

    // From the outermost in. Fixed steps, so a busy panel slows the rings and never makes them jump.
    private val rings = with(colours) {
        listOf(
            Ring(5f, mintTip, Petals(98f, 28, 0f, 10f, violetRoot, violetTip)),
            Ring(15f, mintTip, Petals(88f, 24, 7.5f, 11f, blueRoot, blueTip)),
            Ring(18f, mintTip, Petals(78f, 20, 1f, 11f, cyanRoot, cyanTip)),
            Ring(22.5f, Color.WHITE, Petals(68f, 16, 10f, 10f, mintRoot, mintTip)),
        )
    }
    private val step = object : Runnable {
        override fun run() {
            for (ring in rings) ring.rotation = (ring.rotation + ring.degrees) % 360f
            postDelayed(this, STEP_MS)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setWillNotDraw(false)
        for (ring in rings) addView(ring)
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
        // Up by a tenth of its height: the house shape carries its weight low.
        canvas.translate(-24.5f, -29.4f)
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

    /** Petals that turn together by [degrees] a step, drawn once with their [glow] at the upper right. */
    private inner class Ring(val degrees: Float, private val glow: Int, private val petals: Petals) : View(context) {
        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.centre()
            petals.draw(canvas, glow)
        }
    }

    /** One reusable curved petal per ring. At radius 54 even the lower corners of the 49-unit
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

        /** Every petal, then the ones within 60 degrees of the upper right again in [glow], fading to both sides. */
        fun draw(canvas: Canvas, glow: Int) {
            canvas.save()
            canvas.rotate(offset)
            repeat(count) {
                canvas.drawPath(path, paint)
                canvas.rotate(360f / count)
            }
            val bright = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = glow }
            repeat(count) { index ->
                val away = abs((offset + index * 360f / count + 135f) % 360f - 180f)
                if (away < 60f) {
                    bright.alpha = (75 * (1 + cos(away * PI / 60))).roundToInt()
                    canvas.drawPath(path, bright)
                }
                canvas.rotate(360f / count)
            }
            canvas.restore()
        }
    }

    private companion object {
        const val STEP_MS = 250L
    }
}
