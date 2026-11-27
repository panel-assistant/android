package io.panelassistant.android.control

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import io.panelassistant.android.PanelTokens
import io.panelassistant.android.platform.RootShell
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The `identify` button: the panel shows its own name full screen with a pulsing border and blinks its
 * LED, so an owner standing in front of several panels can tell which one Panel Assistant means.
 *
 * One press starts an episode; a press during it only restarts the [durationMs] countdown. The episode
 * ends when the countdown runs out or when someone touches the panel, and the end puts back what the
 * start changed: the overlay goes, the LED is re-derived from persisted intent, and a screen that was
 * dark when the episode began goes dark again. Whether it was dark is captured once per episode, so a
 * re-press on the lit screen the episode itself produced cannot leave a sleeping panel awake.
 *
 * The seams are all injected so the rule is a unit test; [PanelIdentifier] supplies the Android ones.
 */
internal class PanelIdentifySession(
    private val screen: Screen,
    private val overlay: Overlay,
    private val led: Led,
    private val timer: Timer,
    private val durationMs: Long = DURATION_MS,
) {
    interface Screen {
        /** Wake the screen and keep it lit; whether it was dark before, or null when it could not be woken. */
        fun wakeAndHold(): Boolean?

        /** Let the screen go again, returning it to dark when [wasDark]. */
        fun release(wasDark: Boolean)
    }

    interface Overlay {
        /** Show [name] over everything on screen; [onTouch] fires on a touch. False when it could not attach. */
        fun show(name: String, onTouch: () -> Unit): Boolean

        fun hide()
    }

    interface Led {
        fun startBlinking()

        /** Stop blinking and put the LED back to its persisted state. */
        fun stopAndRestore()
    }

    interface Timer {
        /** Run [action] after [delayMs] off the caller's thread; the result cancels it. */
        fun schedule(delayMs: Long, action: () -> Unit): () -> Unit
    }

    private class Episode(val wasDark: Boolean, var generation: Long, var cancel: () -> Unit)

    private val lock = Any()
    private var episode: Episode? = null
    private var generation = 0L

    fun active(): Boolean = synchronized(lock) { episode != null }

    /** Start an episode, or restart the countdown of the running one. True once the overlay is showing. */
    fun identify(name: String): Boolean = synchronized(lock) {
        val token = ++generation
        episode?.let { running ->
            running.cancel()
            running.generation = token
            running.cancel = timer.schedule(durationMs) { end(token) }
            return true
        }
        val wasDark = screen.wakeAndHold() ?: return false
        // A touch arrives on the main thread while this thread may be waiting for it, so it only queues the end.
        if (!overlay.show(name) { timer.schedule(0L) { end(null) } }) {
            screen.release(wasDark)
            return false
        }
        led.startBlinking()
        episode = Episode(wasDark, token, timer.schedule(durationMs) { end(token) })
        true
    }

    /** End the running episode; a countdown from an earlier press ([token] no longer current) ends nothing. */
    private fun end(token: Long?) {
        synchronized(lock) {
            val running = episode ?: return
            if (token != null && token != running.generation) return
            episode = null
            running.cancel()
            runCatching { overlay.hide() }.onFailure { Log.w(TAG, "identify overlay hide failed", it) }
            runCatching { led.stopAndRestore() }.onFailure { Log.w(TAG, "identify LED restore failed", it) }
            runCatching { screen.release(running.wasDark) }.onFailure { Log.w(TAG, "identify screen restore failed", it) }
        }
    }

    companion object {
        const val DURATION_MS = 10_000L
        private const val TAG = "ha-paneld/identify"
    }
}

/** The service's identify episode over the real screen, overlay window and LED. */
internal class PanelIdentifier(
    context: Context,
    screen: ScreenController,
    ledEffect: LedEffectController,
    /** Re-derive the LED from persisted intent through the current runtime, never from a snapshot. */
    restoreLed: () -> Unit,
    publishScreenOn: () -> Unit,
    publishScreenOff: () -> Unit,
    root: RootShell = Su,
) {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "panel-identify").apply { isDaemon = true }
    }
    private val session = PanelIdentifySession(
        screen = ScreenSeam(screen, publishScreenOn, publishScreenOff),
        overlay = IdentifyOverlayWindow(context, root),
        led = IdentifyLedBlink(ledEffect, restoreLed),
        timer = object : PanelIdentifySession.Timer {
            override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
                val future = executor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
                return { future.cancel(false) }
            }
        },
    )

    fun identify(name: String): Boolean = session.identify(name)

    /**
     * The visible hold wakes the screen and refuses every app-controlled off for the episode. A panel
     * auto-sleep put to sleep is left to auto-sleep, which every completed wake already notifies: it
     * sleeps the panel again under its own epoch, so presence can still wake it. Any other dark panel is
     * turned off again the way a Home Assistant screen-off does it.
     */
    private class ScreenSeam(
        private val screen: ScreenController,
        private val publishScreenOn: () -> Unit,
        private val publishScreenOff: () -> Unit,
    ) : PanelIdentifySession.Screen {
        private var automatic = false

        override fun wakeAndHold(): Boolean? {
            val dark = screen.isIntendedOff() || !screen.isOn() || screen.looksDark()
            automatic = dark && screen.automaticRecoveryEpoch() != null
            if (!screen.acquireVisibleHold(this)) return null
            if (dark) runCatching(publishScreenOn)
            return dark
        }

        override fun release(wasDark: Boolean) {
            screen.releaseVisibleHold(this)
            if (!wasDark || automatic) return
            if (screen.sleep() == SleepOutcome.APPLIED) runCatching(publishScreenOff)
            else Log.w(TAG, "identify could not return the screen to off")
        }
    }

    private class IdentifyLedBlink(
        private val ledEffect: LedEffectController,
        private val restoreLed: () -> Unit,
    ) : PanelIdentifySession.Led {
        @Volatile private var blinking: Thread? = null

        override fun startBlinking() {
            // No LED, or another indication (the camera light) holds it: identify goes on without a blink.
            val hold = ledEffect.hold() ?: return
            blinking = Thread({
                var lit = false
                try {
                    while (!Thread.currentThread().isInterrupted) {
                        lit = !lit
                        if (lit) hold.setSolid(255, 255, 255) else hold.setOff()
                        Thread.sleep(BLINK_STEP_MS)
                    }
                } catch (_: InterruptedException) {
                    // Ending the episode.
                } finally {
                    hold.close()
                    runCatching(restoreLed).onFailure { Log.w(TAG, "identify LED restore failed", it) }
                }
            }, "panel-identify-led").apply { isDaemon = true; start() }
        }

        override fun stopAndRestore() {
            val thread = blinking ?: return
            blinking = null
            thread.interrupt()
            thread.join(LED_JOIN_MS)
        }
    }

    /**
     * A full-screen `TYPE_APPLICATION_OVERLAY` window, the type the camera light, navigation bar and
     * touch-to-wake overlays already use, so it covers whatever app is in front, not only the built-in
     * renderer. It takes touches, so the touch that ends identify does not also press the page under it.
     */
    private class IdentifyOverlayWindow(private val context: Context, private val root: RootShell) : PanelIdentifySession.Overlay {
        private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val main = Handler(Looper.getMainLooper())
        private var view: IdentifyView? = null

        override fun show(name: String, onTouch: () -> Unit): Boolean {
            val canDraw = { Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context) }
            if (!OwnOverlayPermission.ensure(context.packageName, root, canDraw, TAG)) return false
            var attached = false
            val done = CountDownLatch(1)
            if (!main.post {
                    try {
                        view?.let { runCatching { wm.removeView(it) } }
                        val candidate = IdentifyView(context, name, onTouch)
                        val params = WindowManager.LayoutParams(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT,
                        )
                        attached = runCatching { wm.addView(candidate, params); view = candidate; candidate.startPulse(); true }
                            .onFailure { Log.w(TAG, "identify overlay addView failed: ${it.javaClass.simpleName}") }
                            .getOrDefault(false)
                    } finally {
                        done.countDown()
                    }
                }
            ) return false
            return runCatching { done.await(MAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false) && attached
        }

        override fun hide() {
            main.post {
                view?.let { it.stopPulse(); runCatching { wm.removeView(it) } }
                view = null
            }
        }
    }

    /** The panel's name, as large as fits, centred on a dark backdrop inside a stepped pulsing border. */
    private class IdentifyView(context: Context, private val name: String, private val onTouch: () -> Unit) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = PanelTokens.Overlay.IDENTIFY_BORDER
            style = Paint.Style.STROKE
            strokeWidth = BORDER_DP * density
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = PanelTokens.Overlay.IDENTIFY_TEXT
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private var bright = true
        private var touched = false

        // Two stepped levels rather than an animator: two redraws a second instead of one per frame.
        private val pulse = object : Runnable {
            override fun run() {
                bright = !bright
                invalidate()
                postDelayed(this, BLINK_STEP_MS)
            }
        }

        fun startPulse() { removeCallbacks(pulse); postDelayed(pulse, BLINK_STEP_MS) }

        fun stopPulse() = removeCallbacks(pulse)

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(PanelTokens.Overlay.IDENTIFY_BACKDROP)
            border.alpha = if (bright) 255 else 70
            val inset = border.strokeWidth / 2f
            canvas.drawRect(inset, inset, width - inset, height - inset, border)
            val room = width - 2f * (border.strokeWidth + MARGIN_DP * density)
            text.textSize = height * 0.22f
            val measured = text.measureText(name)
            if (measured > room && measured > 0f) text.textSize *= room / measured
            val baseline = height / 2f - (text.descent() + text.ascent()) / 2f
            canvas.drawText(name, width / 2f, baseline, text)
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !touched) {
                touched = true
                onTouch()
            }
            return true
        }
    }

    companion object {
        private const val TAG = "ha-paneld/identify"
        private const val BLINK_STEP_MS = 500L
        private const val LED_JOIN_MS = 2_000L
        private const val MAIN_TIMEOUT_MS = 1_000L
        private const val BORDER_DP = 12
        private const val MARGIN_DP = 24
    }
}
