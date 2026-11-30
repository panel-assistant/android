package io.panelassistant.android.gesture

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

/** One touch event as [PanelGestureRecognizer] reads it: its masked action, time, and each pointer's view-local px. */
internal class PanelTouch(val action: Int, val timeMs: Long, val xs: FloatArray, val ys: FloatArray) {
    val pointers: Int get() = xs.size

    companion object {
        fun of(ev: MotionEvent): PanelTouch {
            val count = ev.pointerCount
            return PanelTouch(
                ev.actionMasked, ev.eventTime,
                FloatArray(count) { ev.getX(it) }, FloatArray(count) { ev.getY(it) },
            )
        }
    }
}

/**
 * Recognises the dashboard's configurable touch triggers from the stream its container sees, by where a
 * gesture starts and how it moves, never by what the page does with it: the side edges (`edge_left`,
 * `edge_right`), two-finger swipes and double tap, and held corners. The top-edge pull stays with the
 * pull-to-refresh layout, and the bottom-edge swipe with [io.panelassistant.android.control.BottomSwipeDetector].
 *
 * Pure Kotlin over [PanelTouch] so the JVM tests feed it the same sequences the container does. It never
 * delays a touch: [onTouch] answers false until a bound trigger is recognised, and only then true, from which
 * point the container takes the stream and the page sees a touchcancel. A trigger whose action is
 * [PanelGestures.NONE] is never tracked, so it intercepts nothing. A one-finger touch away from the edge
 * bands and corners is never taken.
 */
internal class PanelGestureRecognizer(
    private val metrics: Metrics,
    /** The effective action of a trigger, read when a gesture starts and again when it fires. */
    private val action: (String) -> String,
    private val fire: (trigger: String, action: String) -> Unit,
) {
    /** Thresholds in px and ms; the container derives each from a named dp constant or ViewConfiguration. */
    class Metrics(
        val edgeBandPx: Float,
        val edgeTravelPx: Float,
        val cornerPx: Float,
        val touchSlopPx: Float,
        val twoFingerTravelPx: Float,
        val secondPointerMs: Long,
        val doubleTapMs: Long,
        val tapMs: Long,
        val holdMs: Long,
    )

    private var seq = 0L
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var edge: String? = null
    private var hold: String? = null
    private var twoArmed = false
    private var two = false
    private var twoTap = false
    private val twoStart = FloatArray(4)
    private var stealNext = false
    private var done = true
    private var lastTwoTapUp = Long.MIN_VALUE

    /** Still a candidate for some trigger: the container then refuses the page's disallow-intercept request. */
    val tracking: Boolean get() = !done && (edge != null || hold != null || two || stealNext)

    /** The current gesture is a corner-hold candidate: the container posts [onHoldElapsed] for [holdSeq]. */
    val holdArmed: Boolean get() = !done && hold != null
    val holdSeq: Long get() = seq

    private fun bound(trigger: String) = action(trigger) != PanelGestures.NONE

    /**
     * Feed one event of a view [width] by [height] px. [enabled] is read at the gesture's DOWN: the screen is on
     * and the dashboard is the Panel Assistant built-in one. Returns true when the container must take the
     * stream from this event on.
     */
    fun onTouch(t: PanelTouch, width: Int, height: Int, enabled: Boolean): Boolean {
        if (t.action == MotionEvent.ACTION_DOWN) {
            start(t, width, height, enabled)
            return false
        }
        if (stealNext) {
            stealNext = false
            done = true
            return true
        }
        if (done) {
            if (t.action == MotionEvent.ACTION_UP || t.action == MotionEvent.ACTION_CANCEL) lastTwoTapUp = Long.MIN_VALUE
            return false
        }
        return when (t.action) {
            MotionEvent.ACTION_POINTER_DOWN -> { secondPointer(t); false }
            MotionEvent.ACTION_MOVE -> move(t)
            MotionEvent.ACTION_POINTER_UP -> { edge = null; hold = null; false }
            MotionEvent.ACTION_UP -> up(t)
            else -> { abort(); lastTwoTapUp = Long.MIN_VALUE; false }
        }
    }

    /** The hold timer posted for [expectedSeq] ran out; fires the corner when its finger is still down and still. */
    fun onHoldElapsed(expectedSeq: Long, enabled: Boolean) {
        val trigger = hold ?: return
        if (expectedSeq != seq || done || !enabled) return
        val bound = action(trigger)
        edge = null
        hold = null
        two = false
        if (bound == PanelGestures.NONE) { done = true; return }
        stealNext = true
        fire(trigger, bound)
    }

    /** Another detector took this gesture: nothing more is recognised until the next DOWN. */
    fun abort() {
        done = true
        edge = null
        hold = null
        two = false
        stealNext = false
    }

    private fun start(t: PanelTouch, width: Int, height: Int, enabled: Boolean) {
        seq++
        abort()
        if (!enabled || width <= 0 || height <= 0) return
        done = false
        val x = t.xs[0]
        val y = t.ys[0]
        downX = x
        downY = y
        downTime = t.timeMs
        val band = metrics.edgeBandPx
        edge = when {
            x <= band && bound(PanelGestures.EDGE_LEFT) -> PanelGestures.EDGE_LEFT
            x >= width - band && bound(PanelGestures.EDGE_RIGHT) -> PanelGestures.EDGE_RIGHT
            else -> null
        }
        val corner = metrics.cornerPx
        val left = x <= corner
        val right = x >= width - corner
        val top = y <= corner
        val bottom = y >= height - corner
        hold = when {
            top && left -> PanelGestures.HOLD_TOP_LEFT
            top && right -> PanelGestures.HOLD_TOP_RIGHT
            bottom && left -> PanelGestures.HOLD_BOTTOM_LEFT
            bottom && right -> PanelGestures.HOLD_BOTTOM_RIGHT
            else -> null
        }?.takeIf(::bound)
        twoArmed = TWO_FINGER.any(::bound)
    }

    private fun secondPointer(t: PanelTouch) {
        // A second finger is never an edge swipe or a corner hold.
        edge = null
        hold = null
        if (!two && twoArmed && t.pointers == 2 && t.timeMs - downTime <= metrics.secondPointerMs) {
            two = true
            twoTap = true
            twoStart[0] = t.xs[0]; twoStart[1] = t.ys[0]; twoStart[2] = t.xs[1]; twoStart[3] = t.ys[1]
        } else {
            // A third finger, or a second one that came late: not a two-finger gesture.
            two = false
            twoArmed = false
        }
    }

    private fun move(t: PanelTouch): Boolean {
        if (two) return moveTwo(t)
        if (t.pointers != 1) return false
        val dx = t.xs[0] - downX
        val dy = t.ys[0] - downY
        if (hold != null && hypot(dx, dy) > metrics.touchSlopPx) hold = null
        val inward = when (edge) {
            PanelGestures.EDGE_LEFT -> dx
            PanelGestures.EDGE_RIGHT -> -dx
            else -> return false
        }
        if (inward >= metrics.edgeTravelPx && inward > abs(dy)) return take(edge!!)
        return false
    }

    private fun moveTwo(t: PanelTouch): Boolean {
        if (t.pointers != 2) {
            // One finger lifted: only a tap can still complete, and only if the other stays still.
            if (t.pointers == 1 && minOf(
                    hypot(t.xs[0] - twoStart[0], t.ys[0] - twoStart[1]),
                    hypot(t.xs[0] - twoStart[2], t.ys[0] - twoStart[3]),
                ) > metrics.touchSlopPx
            ) twoTap = false
            return false
        }
        val dx0 = t.xs[0] - twoStart[0]
        val dy0 = t.ys[0] - twoStart[1]
        val dx1 = t.xs[1] - twoStart[2]
        val dy1 = t.ys[1] - twoStart[3]
        if (hypot(dx0, dy0) > metrics.touchSlopPx || hypot(dx1, dy1) > metrics.touchSlopPx) twoTap = false
        val first = direction(dx0, dy0) ?: return false
        val second = direction(dx1, dy1) ?: return false
        if (first != second) {
            // Fingers apart or together: a pinch, which is not ours.
            two = false
            return false
        }
        if (!bound(first)) {
            two = false
            return false
        }
        return take(first)
    }

    private fun up(t: PanelTouch): Boolean {
        val tap = two && twoTap && t.timeMs - downTime <= metrics.tapMs
        done = true
        two = false
        if (!tap || !bound(PanelGestures.TWO_DOUBLE_TAP)) {
            lastTwoTapUp = Long.MIN_VALUE
            return false
        }
        if (lastTwoTapUp != Long.MIN_VALUE && downTime - lastTwoTapUp in 0..metrics.doubleTapMs) {
            lastTwoTapUp = Long.MIN_VALUE
            return take(PanelGestures.TWO_DOUBLE_TAP)
        }
        lastTwoTapUp = t.timeMs
        return false
    }

    private fun take(trigger: String): Boolean {
        val bound = action(trigger)
        abort()
        if (bound == PanelGestures.NONE) return false
        fire(trigger, bound)
        return true
    }

    private fun direction(dx: Float, dy: Float): String? {
        val travel = metrics.twoFingerTravelPx
        return when {
            abs(dx) > abs(dy) && abs(dx) >= travel -> if (dx < 0) PanelGestures.TWO_LEFT else PanelGestures.TWO_RIGHT
            abs(dy) > abs(dx) && abs(dy) >= travel -> if (dy < 0) PanelGestures.TWO_UP else PanelGestures.TWO_DOWN
            else -> null
        }
    }

    companion object {
        /** "Hold one of the four corners for about 1 s": the signed-off Central panel gesture design (2026-11-30). */
        const val CORNER_HOLD_MS = 1_000L

        private val TWO_FINGER = listOf(
            PanelGestures.TWO_LEFT, PanelGestures.TWO_RIGHT, PanelGestures.TWO_UP, PanelGestures.TWO_DOWN,
            PanelGestures.TWO_DOUBLE_TAP,
        )
    }
}
