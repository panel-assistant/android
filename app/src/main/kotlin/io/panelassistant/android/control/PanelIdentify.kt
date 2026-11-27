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
import io.panelassistant.android.hardware.LedEffects
import io.panelassistant.android.platform.RootShell
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    private class Episode(val wasDark: Boolean, var generation: Long) {
        var cancel: () -> Unit = {}
    }

    private val lock = Any()
    private var episode: Episode? = null
    private var generation = 0L
    private var closed = false

    fun active(): Boolean = synchronized(lock) { episode != null }

    /** Start an episode, or restart the countdown of the running one. True once the overlay is showing. */
    fun identify(name: String): Boolean = synchronized(lock) {
        if (closed) return false
        val token = ++generation
        episode?.let { running ->
            running.cancel()
            running.generation = token
            running.cancel = timer.schedule(durationMs) { end { it.generation == token } }
            return true
        }
        val wasDark = screen.wakeAndHold() ?: return false
        val mine = Episode(wasDark, token)
        // A touch arrives on the main thread while this thread may be waiting for it, so it only queues the end,
        // and only of the episode whose overlay was touched: a touch from an expiring overlay ends nothing newer.
        val onTouch = {
            runCatching { timer.schedule(0L) { end { it === mine } } }
                .onFailure { Log.w(TAG, "identify touch after close", it) }
            Unit
        }
        if (!overlay.show(name, onTouch)) {
            screen.release(wasDark)
            return false
        }
        led.startBlinking()
        mine.cancel = timer.schedule(durationMs) { end { it.generation == token } }
        episode = mine
        true
    }

    /** End any running episode and refuse new ones; the owner's teardown calls this once. */
    fun close() {
        synchronized(lock) { closed = true }
        end { true }
    }

    /** End the running episode when [owns] it; a countdown from an earlier press or another episode's touch ends nothing. */
    private fun end(owns: (Episode) -> Boolean) {
        synchronized(lock) {
            val running = episode ?: return
            if (!owns(running)) return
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
    /** The persisted LED state as one frame, read without locks: written by the LED controller's own close. */
    storedLedFrame: () -> LedEffects.Frame?,
    publishScreenOn: () -> Unit,
    publishScreenOff: () -> Unit,
    root: RootShell = Su,
) {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "panel-identify").apply { isDaemon = true }
    }
    private val led = IdentifyLedBlink(ledEffect, restoreLed, BLINK_STEP_MS, storedLedFrame)
    private val session = PanelIdentifySession(
        screen = ScreenSeam(screen, publishScreenOn, publishScreenOff),
        overlay = IdentifyOverlayWindow(context, root),
        led = led,
        timer = object : PanelIdentifySession.Timer {
            override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
                val future = executor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
                return { future.cancel(false) }
            }
        },
    )

    fun identify(name: String): Boolean = session.identify(name)

    /**
     * Service teardown: end a running episode (overlay, LED and screen put back), wait a bounded time for the
     * LED worker to hand its hold back and restore persisted intent (the service closes the LED controller
     * after this), then retire the timer thread.
     */
    fun close() {
        session.close()
        if (!led.drain(LED_DRAIN_MS)) Log.w("ha-paneld/identify", "identify LED worker still in a hardware call at teardown")
        executor.shutdownNow()
    }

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
            return attachOnMain(main::post, MAIN_TIMEOUT_MS, attach = {
                removeShown()
                val candidate = IdentifyView(context, name, onTouch)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                )
                runCatching { wm.addView(candidate, params); view = candidate; candidate.startPulse(); true }
                    .onFailure { Log.w(TAG, "identify overlay addView failed: ${it.javaClass.simpleName}") }
                    .getOrDefault(false)
            }, detach = ::removeShown)
        }

        override fun hide() {
            main.post(::removeShown)
        }

        /** Main thread only. */
        private fun removeShown() {
            view?.let { it.stopPulse(); runCatching { wm.removeView(it) } }
            view = null
        }
    }

    /** The panel's name, as large as fits, centred on a dark backdrop inside a stepped pulsing border. */
    private class IdentifyView(context: Context, private val name: String, private val onTouch: () -> Unit) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = PanelTokens.Overlay.VOICE_ATTENTION
            style = Paint.Style.STROKE
            strokeWidth = BORDER_DP * density
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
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
            canvas.drawColor(PanelTokens.Overlay.DASHBOARD_DARK)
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
        internal const val BLINK_STEP_MS = 500L
        /** Teardown waits for the LED worker at most two blink steps: one step's write and sleep, then its restore. */
        internal const val LED_DRAIN_MS = 2 * BLINK_STEP_MS
        private const val MAIN_TIMEOUT_MS = 1_000L
        private const val BORDER_DP = 12
        private const val MARGIN_DP = 24
    }
}

/**
 * Attach a window on the main thread and wait up to [timeoutMs] for it. The attach, the caller's timeout
 * and the cleanup share one state, so an attach the caller gave up on is never left on screen: a late
 * attach that has not started does nothing, and one that finished after the caller gave up detaches itself.
 */
internal fun attachOnMain(post: (Runnable) -> Boolean, timeoutMs: Long, attach: () -> Boolean, detach: () -> Unit): Boolean {
    val state = AtomicInteger(ATTACH_PENDING)
    val done = CountDownLatch(1)
    val posted = post(Runnable {
        try {
            if (state.get() != ATTACH_PENDING) return@Runnable
            if (!attach()) state.compareAndSet(ATTACH_PENDING, ATTACH_FAILED)
            else if (!state.compareAndSet(ATTACH_PENDING, ATTACH_DONE)) detach()
        } finally {
            done.countDown()
        }
    })
    if (!posted) return false
    runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }
    if (state.compareAndSet(ATTACH_PENDING, ATTACH_ABANDONED)) return false
    return state.get() == ATTACH_DONE
}

private const val ATTACH_PENDING = 0
private const val ATTACH_DONE = 1
private const val ATTACH_FAILED = 2
private const val ATTACH_ABANDONED = 3

/**
 * The identify LED blink. One worker owns the LED hold from the first blink until it lets go, and letting go
 * (close the hold, then re-derive the LED from persisted intent) happens under the same lock a new start
 * takes, so the restore never lands on a newer episode's blink. A start that arrives while the last
 * episode's worker is still inside a slow hardware call keeps that worker blinking instead of skipping.
 */
internal class IdentifyLedBlink(
    private val ledEffect: LedEffectController,
    private val restoreLed: () -> Unit,
    private val stepMs: Long,
    /** Persisted state as a frame, for a controller closed while the blink still holds the LED. */
    private val storedFrame: (() -> LedEffects.Frame?)? = null,
) : PanelIdentifySession.Led {
    private val lock = Any()
    private var wanted = false
    private var worker: Thread? = null

    override fun startBlinking() {
        synchronized(lock) {
            wanted = true
            if (worker != null) return
            // No LED, or another indication (the camera light) holds it: identify goes on without a blink.
            val hold = ledEffect.hold(storedFrame) ?: return
            worker = Thread({ blink(hold) }, "panel-identify-led").apply { isDaemon = true; start() }
        }
    }

    override fun stopAndRestore() {
        synchronized(lock) {
            wanted = false
            worker?.interrupt()
        }
    }

    /** Stop and wait up to [timeoutMs] for the worker to release its hold and restore; true when it has. */
    fun drain(timeoutMs: Long): Boolean {
        stopAndRestore()
        val running = synchronized(lock) { worker } ?: return true
        runCatching { running.join(timeoutMs) }
        return !running.isAlive
    }

    private fun blink(hold: LedEffectController.Hold) {
        var lit = false
        try {
            while (true) {
                synchronized(lock) { if (!wanted) { letGo(hold); return } }
                lit = !lit
                runCatching { if (lit) hold.setSolid(255, 255, 255) else hold.setOff() }
                try { Thread.sleep(stepMs) } catch (_: InterruptedException) { /* stop requested; the loop checks */ }
            }
        } finally {
            synchronized(lock) { if (worker === Thread.currentThread()) letGo(hold) }
        }
    }

    /** Under [lock], once per worker. */
    private fun letGo(hold: LedEffectController.Hold) {
        worker = null
        hold.close()
        Thread.interrupted()
        runCatching(restoreLed).onFailure { Log.w("ha-paneld/identify", "identify LED restore failed", it) }
    }
}
