package io.panelassistant.android.control

import android.os.Handler
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates touch handling and untouchable-relayout tap replay for the swipe-reveal bottom strip
 * over other apps.
 *
 * A non-swipe tap sets [WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE], waits until Android has
 * completed the pre-draw traversal (`relayoutWindow` + `performDraw`) and advanced one frame
 * (`postOnAnimation`), replays the tap once on the nav worker, and restores touchability only after
 * the replay completes (or on timeout). Touches arriving while untouchable or while a strip replay
 * itself is in flight are ignored so a replayed tap can never loop back, while ordinary remote taps
 * landing on the strip are forwarded normally.
 */
internal class StripTapReplay(
    private val wm: WindowManager,
    private val main: Handler,
    private val postToMain: (Runnable) -> Boolean,
    private val isActiveStrip: (View) -> Boolean,
    private val swipeMinPx: () -> Int,
    private val onSwipeUp: () -> Unit,
    private val submitReplay: (action: () -> Unit, finish: () -> Unit) -> Unit,
    private val performTap: (Float, Float) -> Unit,
    private val awaitUntouchable: ((View, () -> Unit, () -> Unit) -> () -> Unit)? = null,
) {
    private val token = AtomicLong()
    private val replaysInFlight = AtomicInteger()
    private var cancelPending: (() -> Unit)? = null

    fun cancel() {
        token.incrementAndGet()
        cancelPending?.invoke()
        cancelPending = null
    }

    fun attach(edge: View, lp: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var swiped = false
        var tapArmed = false
        edge.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if ((lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0 || replaysInFlight.get() > 0) {
                        tapArmed = false
                        return@setOnTouchListener false
                    }
                    downX = e.rawX
                    downY = e.rawY
                    swiped = false
                    tapArmed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tapArmed) return@setOnTouchListener false
                    if (!swiped && downY - e.rawY >= swipeMinPx()) {
                        swiped = true
                        onSwipeUp()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tapArmed = false
                    swiped = false
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!tapArmed) return@setOnTouchListener false
                    tapArmed = false
                    if (!swiped) replayAfterRelayout(edge, lp, downX.toInt().toFloat(), downY.toInt().toFloat())
                    true
                }
                else -> tapArmed
            }
        }
    }

    private fun replayAfterRelayout(edge: View, lp: WindowManager.LayoutParams, x: Float, y: Float) {
        val previousFlags = lp.flags
        lp.flags = previousFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val updated = runCatching { wm.updateViewLayout(edge, lp) }.isSuccess
        if (!updated) {
            lp.flags = previousFlags
            return
        }
        val current = token.incrementAndGet()
        val dispatched = AtomicBoolean(false)
        cancelPending?.invoke()
        val wait = awaitUntouchable ?: ::awaitWindowRelayout
        cancelPending = wait(
            edge,
            {
                if (dispatched.compareAndSet(false, true)) {
                    cancelPending = null
                    if (isActiveStrip(edge) &&
                        token.get() == current &&
                        (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
                    ) {
                        submitReplay(
                            {
                                if (token.get() == current) {
                                    replaysInFlight.incrementAndGet()
                                    try {
                                        performTap(x, y)
                                    } finally {
                                        replaysInFlight.decrementAndGet()
                                    }
                                }
                            },
                            { restoreTouchability(edge, lp, current) },
                        )
                    }
                }
            },
            {
                if (dispatched.compareAndSet(false, true)) {
                    cancelPending = null
                    restoreTouchability(edge, lp, current)
                }
            },
        )
    }

    private fun restoreTouchability(edge: View, lp: WindowManager.LayoutParams, expectedToken: Long) {
        if (token.get() != expectedToken) return
        postToMain(Runnable {
            if (token.get() == expectedToken && isActiveStrip(edge)) {
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                runCatching { wm.updateViewLayout(edge, lp) }
            }
        })
    }

    private fun awaitWindowRelayout(
        view: View,
        onReady: () -> Unit,
        onAbandoned: () -> Unit,
    ): () -> Unit {
        val settled = AtomicBoolean(false)
        var preDraw: ViewTreeObserver.OnPreDrawListener? = null
        var detach: View.OnAttachStateChangeListener? = null
        lateinit var timeout: Runnable

        fun detachListeners() {
            main.removeCallbacks(timeout)
            preDraw?.let { listener ->
                val observer = view.viewTreeObserver
                if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            }
            preDraw = null
            detach?.let { view.removeOnAttachStateChangeListener(it) }
            detach = null
        }

        timeout = Runnable {
            if (settled.compareAndSet(false, true)) {
                detachListeners()
                onAbandoned()
            }
        }

        val onDetach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (settled.compareAndSet(false, true)) detachListeners()
            }
        }
        detach = onDetach
        view.addOnAttachStateChangeListener(onDetach)

        val onPreDraw = ViewTreeObserver.OnPreDrawListener {
            preDraw?.let { listener ->
                val observer = view.viewTreeObserver
                if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            }
            preDraw = null
            view.postOnAnimation {
                if (settled.compareAndSet(false, true)) {
                    detachListeners()
                    onReady()
                }
            }
            true
        }
        preDraw = onPreDraw
        view.viewTreeObserver.addOnPreDrawListener(onPreDraw)
        main.postDelayed(timeout, UNTOUCHABLE_TIMEOUT_MS)
        view.invalidate()

        return {
            if (settled.compareAndSet(false, true)) detachListeners()
        }
    }

    private companion object {
        const val UNTOUCHABLE_TIMEOUT_MS = 250L
    }
}
