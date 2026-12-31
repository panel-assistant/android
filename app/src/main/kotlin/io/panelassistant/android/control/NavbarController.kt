package io.panelassistant.android.control

import io.panelassistant.android.PanelTokens
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.StringRes
import io.panelassistant.android.PanelFont
import io.panelassistant.android.R
import io.panelassistant.android.nativeString
import io.panelassistant.android.noticeWithAlpha
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.util.LatestDispatcher
import io.panelassistant.android.util.submit
import io.panelassistant.android.util.DurableRecoveryMarker
import io.panelassistant.android.platform.RootShell
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.roundToInt

/**
 * Soft on-screen navigation bar drawn as a system overlay (`TYPE_APPLICATION_OVERLAY`). For panels
 * whose firmware suppresses the native Android navigation bar — NSPanel Pro hardcodes
 * `config_showNavigationBar=false`, and both `policy_control` and `qemu.hw.mainkeys` are ignored —
 * so the user otherwise has no Back / Home / Recents. (Replaces the equivalent NSPanelToolsPro
 * feature for users who have uninstalled it.) Four modes:
 *
 * - `Off` — no overlay.
 * - `Always on` — persistent bar pinned to the bottom edge.
 * - `Swipe reveal` — bar hidden; a thin bottom-edge touch strip reveals it for [AUTO_HIDE_MS], then
 *   it auto-hides.
 * - `Native` — the firmware's own navigation bar has authority: this controller draws nothing,
 *   reveals nothing and takes no bottom-edge touches, so the platform's Back / Home / Recents are
 *   untouched. Physically identical to `Off`; the distinction is that `Off` means "no navigation
 *   affordance was wanted" while `Native` means "the system already provides one". Offered only
 *   where the device profile declares `has_native_navbar`, because choosing it on a panel with no
 *   system bar would leave no navigation at all.
 *
 * Buttons (left→right): Back, Launcher, Dashboard, Recents, Reload, Brightness−/+, Volume−/+. The panel has no physical
 * buttons, so the bar doubles as a hardware-button surface — brightness and volume step locally with
 * no round-trip to HA. Back/Recents use the accessibility service's global actions (no root, but
 * `PanelAccessibilityService` must be enabled); Launcher opens the device launcher / app drawer via
 * [SystemController]; brightness/volume go through their controllers — all of those work without a11y.
 * Drawing the overlay needs `SYSTEM_ALERT_WINDOW`, which the panels don't grant by default — we grant
 * it via root appops when available and the op is still unset ([OwnOverlayPermission]); an owner's deny
 * is kept. Without the permission the overlay silently no-ops, like the other root-gated capabilities.
 *
 * All [WindowManager] mutations are posted to the main looper — `addView`/`removeView` must run on the
 * UI thread, but [apply] is called from a command thread.
 */
class NavbarController(
    private val context: Context,
    private val system: SystemController,
    private val volume: VolumeController,
    private val brightness: BrightnessController,
    private val launcherPkg: () -> String,
    // Dashboard selection shared by the foreground-only Dashboard action and the force-stop+relaunch
    // Reload action (blank => the automatic built-in renderer; see [SystemController.resolveDashboard]).
    private val dashboardPkg: () -> String,
    // Back/Recents and tap route preference; live failure falls through when su fallback is allowed (see NavActions).
    private val appCanSu: Boolean,
    // Omit the Recents button on panels whose firmware has no overview screen (e.g. Tuya TPA10).
    private val hasRecents: Boolean,
    private val allowSuFallback: Boolean = true,
    // Notify HA after a LOCAL navbar change so light.<panel>_screen / number.<panel>_volume don't go
    // stale (the bar steps brightness/volume directly, bypassing the command path).
    private val onBrightnessChanged: (Int) -> Unit = {},
    private val onBrightnessApplied: () -> Unit = {},
    private val onVolumeChanged: () -> Unit = {},
    private val overlayHeld: () -> Boolean = { Settings.canDrawOverlays(context) },
    // Not [Su]: `wm` takes seconds while the app starts, and all other root work would wait behind it.
    private val overscanRoot: RootShell = SuShell(),
    private val overlayRoot: RootShell = Su,
    // How a physical mode change reaches the main thread; a JVM test runs it inline to see the windows added.
    private val postModeToMain: ((Runnable) -> Boolean)? = null,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()
    private var generation = 0L
    private var navGeneration = 0L
    private var closed = false
    private var cleanupSubmitted = false
    private val navActionGate = ReentrantReadWriteLock()
    private val overscanApplyLock = Any()
    private val overscanRecovery = NavbarOverscanRecovery(
        marker = DurableRecoveryMarker(context.noBackupFilesDir.resolve(OVERSCAN_RECOVERY_FILE)),
        // One process a command: a second root shell kept open would serve nothing else.
        run = { overscanRoot.runSingleAttempt(it) },
        runOutput = { overscanRoot.runOutputIsolatedBounded(it, OVERSCAN_OUTPUT_BYTES) },
    )

    private var bar: View? = null      // the visible button row
    private var hideAfterMs = AUTO_HIDE_MS
    private var strip: View? = null    // the swipe-reveal edge trigger (Swipe-reveal mode only)
    private var brightLabel: TextView? = null  // live brightness % (wide panels only)
    private var volLabel: TextView? = null     // live volume % (wide panels only)
    private var volReceiver: BroadcastReceiver? = null  // refreshes volLabel on external volume changes
    private val hideRunnable = Runnable { animateBarOut() }
    private val repeaters = mutableSetOf<Runnable>()

    // Narrow-panel pop-up slider (brightness/volume): a small separate overlay above the bar. Only one open
    // at a time; [sliderKind] tracks which control owns it so re-tapping the same icon toggles it shut.
    private var sliderView: View? = null
    private var sliderKind: Slider? = null
    private val sliderHide = Runnable { dismissSlider() }

    private enum class Slider { BRIGHTNESS, VOLUME }

    private data class ModeWork(
        val generation: Long,
        val mode: String,
        val cleanup: Boolean = false,
        val completion: CompletableFuture<NavbarModeApplyOutcome>? = null,
    )
    private data class NavWork(val generation: Long, val action: () -> Unit, val finish: () -> Unit)

    private val modeDispatcher = LatestDispatcher.singleSlot<ModeWork>(
        threadName = "navbar-mode",
        consume = ::consumeModeWork,
        onDiscard = { work ->
            work.completion?.complete(
                NavbarModeApplyOutcome(
                    work.mode,
                    if (isClosed()) NavbarModeApplyStatus.CLOSED else NavbarModeApplyStatus.SUPERSEDED,
                ),
            )
        },
    )
    private val navDispatcher = LatestDispatcher.singleSlot<NavWork>(
        threadName = "navbar-action",
        consume = ::consumeNavWork,
        onDiscard = { it.finish() },
    )

    @Volatile
    var mode: String = MODE_OFF
        private set

    /** Last complete physical mode. [mode] is the latest desired value and may remain pending after a
     * failed actuation; callbacks that mutate overlays must follow this applied value instead. */
    @Volatile private var appliedMode: String = MODE_OFF

    init {
        // While any of this app's own screen activities is in front, it detects the reveal swipe inside its
        // own view hierarchy, so the touch-consuming overlay strip must not sit over it (see
        // [OwnScreenForeground]); re-arm when another app, Android dialog, or file picker returns to the
        // front. Single-slot: a service restart's new controller overwrites this cleanly even if the old
        // one's cleanup() didn't run.
        OwnScreenForeground.setListener { onOwnScreenForeground() }
    }

    /**
     * Idempotent: enqueue a rebuild of the overlay state for [newMode]. Calls from commands, startup, or the
     * settings UI conflate into one latest-value slot; blocking permission and overscan work runs on the
     * controller's single mode worker, while every [WindowManager] mutation remains on the main thread.
     */
    fun apply(newMode: String) {
        val m = normalise(newMode)
        submitMode(m)
    }

    /** Return an acknowledgement that completes only after both privileged display state and the
     * main-thread overlay mutation have completed. */
    internal fun applyAsync(newMode: String): CompletableFuture<NavbarModeApplyOutcome> {
        val m = normalise(newMode)
        val completion = CompletableFuture<NavbarModeApplyOutcome>()
        submitMode(m, completion)
        return completion
    }

    /** Restore [previousMode] only while [expectedMode] is still the latest desired request. This makes
     * persistence/timeout compensation unable to overwrite a newer authoritative navbar transition. */
    internal fun rollbackAsync(
        expectedMode: String,
        previousMode: String,
    ): CompletableFuture<NavbarModeApplyOutcome> {
        val expected = normalise(expectedMode)
        val previous = normalise(previousMode)
        val completion = CompletableFuture<NavbarModeApplyOutcome>()
        val admission = synchronized(lifecycleLock) {
            when {
                closed -> {
                    completion.complete(NavbarModeApplyOutcome(previous, NavbarModeApplyStatus.CLOSED))
                    LatestDispatcher.Admission.CLOSED
                }
                mode != expected -> {
                    completion.complete(NavbarModeApplyOutcome(previous, NavbarModeApplyStatus.SUPERSEDED))
                    LatestDispatcher.Admission.COALESCED
                }
                else -> {
                    generation += 1
                    mode = previous
                    modeDispatcher.submit(ModeWork(generation, previous, completion = completion))
                }
            }
        }
        recordAdmission(FeatureCostOperation.NAVBAR_MODE_APPLY, admission, modeDispatcher.pendingCount())
        return completion
    }

    private fun submitMode(
        mode: String,
        completion: CompletableFuture<NavbarModeApplyOutcome>? = null,
    ) {
        val admission = synchronized(lifecycleLock) {
            if (closed) {
                completion?.complete(NavbarModeApplyOutcome(mode, NavbarModeApplyStatus.CLOSED))
                return@synchronized LatestDispatcher.Admission.CLOSED
            }
            generation += 1
            this.mode = mode
            modeDispatcher.submit(ModeWork(generation, mode, completion = completion))
        }
        recordAdmission(FeatureCostOperation.NAVBAR_MODE_APPLY, admission, modeDispatcher.pendingCount())
    }

    private fun consumeModeWork(work: ModeWork) {
        FeatureCosts.registry.setBacklog(FeatureCostOperation.NAVBAR_MODE_APPLY, 0)
        val cost = FeatureCosts.registry.span(FeatureCostOperation.NAVBAR_MODE_APPLY).work(units = 1)
        try {
            if (work.cleanup) {
                try {
                    performCleanup()
                    work.completion?.complete(NavbarModeApplyOutcome(work.mode, NavbarModeApplyStatus.APPLIED))
                    cost.close()
                } finally {
                    // Process-exit recovery waits for this worker to terminate before independently
                    // retrying overscan. Always close it even when platform cleanup throws.
                    modeDispatcher.close()
                }
            } else if (!isCurrent(work)) {
                cost.outcome(FeatureCostOutcome.CANCELLED)
                work.completion?.complete(NavbarModeApplyOutcome(work.mode, NavbarModeApplyStatus.SUPERSEDED))
                cost.close()
            } else {
                // Keep the mode worker occupied until the main-thread mutation acknowledges. Otherwise
                // a conflated successor can start its platform transition while this one is still pending.
                val succeeded = performApply(work)
                val status = when {
                    succeeded -> NavbarModeApplyStatus.APPLIED
                    !isCurrent(work) -> NavbarModeApplyStatus.SUPERSEDED
                    else -> NavbarModeApplyStatus.FAILED
                }
                if (status != NavbarModeApplyStatus.APPLIED) cost.outcome(
                    if (status == NavbarModeApplyStatus.SUPERSEDED) FeatureCostOutcome.CANCELLED
                    else FeatureCostOutcome.FAILURE,
                )
                work.completion?.complete(NavbarModeApplyOutcome(work.mode, status))
                cost.close()
            }
        } catch (e: Exception) {
            cost.outcome(FeatureCostOutcome.FAILURE)
            Log.w(TAG, "navbar mode apply failed", e)
            work.completion?.complete(NavbarModeApplyOutcome(work.mode, NavbarModeApplyStatus.FAILED))
            cost.close()
        }
    }

    private fun performApply(work: ModeWork): Boolean {
        val target = work.mode
        val previous = appliedMode
        // Permission failure must be side-effect free: in particular, never create a persistent crop that
        // cannot be accompanied by the bar which explains and controls it.
        // Only the modes that draw a bar need SYSTEM_ALERT_WINDOW. Off and Native both draw nothing, so
        // neither may trigger the root appops grant — Native in particular runs on panels whose firmware
        // already provides navigation, where asking for an overlay permission would be gratuitous.
        val permissionReady = target !in OVERLAY_MODES || ensureOverlayPermission()
        if (!permissionReady) offerOverlayPermission(work)
        if (!permissionReady || !isCurrent(work)) return false

        val transaction = transactNavbarMode(
            previousMode = previous,
            targetMode = target,
            permissionReady = true,
            applyOverscanFor = ::applyOverscanForMode,
            applyOverlayFor = ::applyOverlayMode,
        )
        if (!transaction.applied) {
            if (!transaction.rollbackSucceeded) {
                Log.e(TAG, "navbar transition failed and prior physical mode could not be restored")
            }
            return false
        }
        if (!isCurrent(work)) {
            val rolledBack = restorePhysicalMode(previous)
            if (!rolledBack) Log.e(TAG, "superseded navbar transition could not restore prior mode")
            return false
        }

        return try {
            updateModeBindings(target)
            val committed = synchronized(lifecycleLock) {
                if (!isCurrentLocked(work)) return@synchronized false
                appliedMode = target
                true
            }
            if (committed && target == MODE_SWIPE) onOwnScreenForeground()
            if (!committed) {
                val rolledBack = restorePhysicalMode(previous)
                runCatching { updateModeBindings(previous) }
                if (!rolledBack) Log.e(TAG, "superseded navbar binding update could not restore prior mode")
            }
            committed
        } catch (failure: Exception) {
            Log.w(TAG, "navbar binding update failed; restoring prior mode", failure)
            val rolledBack = restorePhysicalMode(previous)
            runCatching { updateModeBindings(previous) }
            if (!rolledBack) Log.e(TAG, "navbar binding failure could not restore prior physical mode")
            false
        }
    }

    private fun restorePhysicalMode(mode: String): Boolean =
        applyOverscanForMode(mode) &&
            applyOverlayMode(mode)

    private fun applyOverscanForMode(target: String): Boolean {
        if (target == MODE_ALWAYS) return !appCanSu || applyOwnedOverscan(BAR_HEIGHT_DP)
        // Avoid making ordinary Off/Swipe startup depend on transient su readiness when this process has
        // never applied a crop and no crash-recovery marker says an older process left one behind. A crop
        // can still predate the marker: the app under its earlier package id is uninstalled by the move to
        // this one, and the Always on crop it set outlives it. Zero that where root allows, without
        // letting the result decide the mode change.
        if (!overscanRecovery.isArmed()) {
            if (appCanSu) synchronized(overscanApplyLock) { overscanRecovery.clearUnowned() }
            return true
        }
        return applyOwnedOverscan(0)
    }

    private fun applyOverlayMode(target: String): Boolean = postOnMain {
        main.removeCallbacks(hideRunnable)
        removeBar(); removeStrip()
        when (target) {
            MODE_ALWAYS -> addBar(autoHide = false)
            MODE_SWIPE -> OwnScreenForeground.inFront || addStrip()
            else -> true
        }
    }

    private fun updateModeBindings(target: String) {
        // The receiver exists to keep the drawn bar's volume readout in step with external changes, so it
        // is tied to the modes that draw one rather than to "not Off".
        setVolumeReceiver(target in OVERLAY_MODES)
        synchronized(lifecycleLock) {
            BuiltinDashboard.setNavbarRevealHandler(
                if (target == MODE_SWIPE && canDraw()) ::onSwipe else null,
            )
        }
    }

    private fun setVolumeReceiver(enabled: Boolean) {
        synchronized(lifecycleLock) {
            if (!enabled) {
                unregisterVolumeReceiverLocked()
                return
            }
            // closeAdmission unregistered it synchronously from onDestroy; a mode apply still in flight
            // must not register it again, or it outlives the service's teardown.
            if (volReceiver != null || closed) return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    main.post { if (!isClosed()) updateVolLabel() }
                }
            }
            // "android.media.VOLUME_CHANGED_ACTION" is an @hide constant — use the string literal.
            // RECEIVER_EXPORTED is required from API 33 for receiving system broadcasts.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, IntentFilter(VOLUME_CHANGED_ACTION), Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, IntentFilter(VOLUME_CHANGED_ACTION))
            }
            volReceiver = receiver
        }
    }

    private fun unregisterVolumeReceiverLocked() {
        volReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        volReceiver = null
    }

    private fun postOnMain(action: () -> Boolean): Boolean {
        val completion = CompletableFuture<Boolean>()
        val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        val task = Runnable {
            if (valid.compareAndSet(true, false)) {
                completion.complete(runCatching(action).getOrDefault(false))
            }
        }
        val admitted = postModeToMain?.invoke(task) ?: main.post(task)
        if (!admitted) completion.complete(false)
        return try {
            completion.get(MAIN_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: Exception) {
            // If the runnable has not started, invalidate it so a late main-looper recovery cannot apply
            // the stale target after this worker has compensated/advanced to a newer generation. If it is
            // already executing, the queued rollback follows it on the same looper and restores ordering.
            valid.set(false)
            Log.w(TAG, "navbar main-thread acknowledgement timed out", failure)
            false
        }
    }

    private fun isCurrent(work: ModeWork): Boolean =
        synchronized(lifecycleLock) { isCurrentLocked(work) }

    private fun isCurrentLocked(work: ModeWork): Boolean =
        !closed && generation == work.generation && mode == work.mode

    private fun isClosed(): Boolean = synchronized(lifecycleLock) { closed }

    private fun performCleanup() {
        synchronized(lifecycleLock) {
            BuiltinDashboard.setNavbarRevealHandler(null)
            OwnScreenForeground.setListener(null)
            unregisterVolumeReceiverLocked()
        }
        main.post { tearDownViews() }
        if (appCanSu || overscanRecovery.isArmed()) resetOverscanForCleanup()
    }

    private fun consumeNavWork(work: NavWork) {
        FeatureCosts.registry.setBacklog(FeatureCostOperation.NAVBAR_ACTION, 0)
        val cost = FeatureCosts.registry.span(FeatureCostOperation.NAVBAR_ACTION).work(units = 1)
        val gate = navActionGate.readLock()
        gate.lock()
        try {
            val current = synchronized(lifecycleLock) {
                !closed && navGeneration == work.generation
            }
            if (!current) {
                cost.outcome(FeatureCostOutcome.CANCELLED)
            } else {
                runCatching { work.action() }
                    .onFailure { cost.outcome(FeatureCostOutcome.FAILURE) }
            }
        } finally {
            gate.unlock()
            work.finish()
            cost.close()
        }
    }

    private fun submitNavWork(action: () -> Unit, finish: () -> Unit) {
        val work = synchronized(lifecycleLock) {
            if (closed) null else NavWork(navGeneration, action, finish)
        }
        if (work == null) {
            finish()
            recordAdmission(FeatureCostOperation.NAVBAR_ACTION, LatestDispatcher.Admission.CLOSED, 0)
            return
        }
        val admission = navDispatcher.submit(work)
        recordAdmission(FeatureCostOperation.NAVBAR_ACTION, admission, navDispatcher.pendingCount())
    }

    private fun recordAdmission(
        operation: FeatureCostOperation,
        admission: LatestDispatcher.Admission,
        backlog: Int,
    ) {
        when (admission) {
            LatestDispatcher.Admission.ACCEPTED -> Unit
            LatestDispatcher.Admission.COALESCED ->
                FeatureCosts.registry.recordCoalesced(operation)
            LatestDispatcher.Admission.REJECTED, // unreachable for a single slot; dropped if it ever occurred
            LatestDispatcher.Admission.CLOSED ->
                FeatureCosts.registry.recordDropped(operation)
        }
        FeatureCosts.registry.setBacklog(operation, backlog)
    }

    /** One of this app's own screen activities took or left the front. In Swipe-reveal mode, suppress the
     *  touch-consuming strip while any own screen is in front (each detects the reveal inside the screen)
     *  and re-arm otherwise. Re-reads [OwnScreenForeground.inFront] on main so rapid transitions converge
     *  to the live state. No-op in Off / Always-on / Native. */
    private fun onOwnScreenForeground() {
        main.post {
            if (isClosed() || appliedMode != MODE_SWIPE) return@post
            if (OwnScreenForeground.inFront) removeStrip() else addStrip()
        }
    }

    // --- overlay construction (main thread only) ---

    private fun addBar(autoHide: Boolean): Boolean {
        if (bar != null) return true
        if (!canDraw()) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not held (no root to grant it, or turned off); navbar suppressed")
            return false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(BAR_BG)
            gravity = Gravity.CENTER_VERTICAL
        }
        // Wide panels (e.g. landscape TPA10) keep the ±-pairs with the live % readout; narrow panels (a
        // portrait NSPanel 120P) have no room for that, so they collapse each control to a single icon that
        // opens a vertical pop-up slider — which also leaves room for both Dashboard and Reload.
        if (widthDp() >= VALUE_WIDTH_THRESHOLD_DP) buildWideRow(row, autoHide)
        else buildNarrowRow(row, autoHide)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            dp(BAR_HEIGHT_DP),
            overlayType(),
            // Not focusable (don't steal key focus from the dashboard) but still touchable.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                edgeLayout(),
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM; y = -overscanRecovery.croppedPx }
        try {
            // Slide up from the bottom edge: start translated fully below the window frame, animate to 0.
            row.translationY = dp(BAR_HEIGHT_DP).toFloat()
            wm.addView(row, lp)
            row.animate().translationY(0f).setDuration(ANIM_MS).start()
            bar = row
            if (autoHide) scheduleHide()
            return true
        } catch (e: Exception) {
            Log.w(TAG, "addView(bar) failed", e)
            return false
        }
    }

    /** Wide layout: nav group (Back · Launcher · Dashboard · [Recents] · Reload) + the ±-pairs with the live % readout.
     *  Each ±/value triple's members are weight [TIGHTEN] (35% tighter), with the reclaimed weight as
     *  spacers either side so the group keeps its default slot and nav spacing is untouched. */
    private fun buildWideRow(row: LinearLayout, autoHide: Boolean) {
        val side = 3 * (1f - TIGHTEN) / 2f
        // Match every group boundary to the triple→separator gap (bar ends + nav→separator), accounting for
        // nav cells (½ = 0.5) being wider than triple cells (½ = TIGHTEN/2).
        val edge = (side + TIGHTEN / 2f - 0.5f).coerceAtLeast(0f)
        row.addView(spacer(edge))
        addNavGroup(row, autoHide)
        row.addView(spacer(edge))
        row.addView(separator())
        row.addView(spacer(side))
        row.addView(repeatButton(R.drawable.ic_nav_bright_down, R.string.nav_brightness_down, autoHide) { stepBrightness(-BRIGHT_STEP); updateBrightLabel() })
        valueLabel().also { brightLabel = it; row.addView(it) }
        row.addView(repeatButton(R.drawable.ic_nav_bright_up, R.string.nav_brightness_up, autoHide) { stepBrightness(+BRIGHT_STEP); updateBrightLabel() })
        row.addView(spacer(side))
        row.addView(separator())
        row.addView(spacer(side))
        row.addView(repeatButton(R.drawable.ic_nav_vol_down, R.string.nav_volume_down, autoHide) { volume.step(up = false); updateVolLabel(); onVolumeChanged() })
        valueLabel().also { volLabel = it; row.addView(it) }
        row.addView(repeatButton(R.drawable.ic_nav_vol_up, R.string.nav_volume_up, autoHide) { volume.step(up = true); updateVolLabel(); onVolumeChanged() })
        row.addView(spacer(side))
        updateBrightLabel(); updateVolLabel()
    }

    /** Narrow layout (portrait NSPanel 120P): everything is a single weight-1.0 icon, evenly spread —
     *  Back · Launcher · Dashboard · [Recents] · Reload | Brightness | Volume. Brightness/Volume each open a vertical
     *  pop-up slider above the icon (there's no room for ±-pairs or a % label). */
    private fun buildNarrowRow(row: LinearLayout, autoHide: Boolean) {
        addNavGroup(row, autoHide)
        row.addView(separator())
        row.addView(sliderButton(R.drawable.ic_nav_bright_up, R.string.nav_brightness, Slider.BRIGHTNESS))
        row.addView(separator())
        row.addView(sliderButton(R.drawable.ic_nav_vol_up, R.string.nav_volume, Slider.VOLUME))
    }

    /** Back · Launcher · Dashboard · [Recents] · Reload — the navigation cluster shared by both layouts. Back/Recents/
     *  Launcher run a slow su / activity call, so navButton offloads it and holds the press highlight until
     *  it completes. Dashboard foregrounds the resolved renderer without reloading; Reload remains the
     *  explicit force-stop/relaunch recovery action. */
    private fun addNavGroup(row: LinearLayout, autoHide: Boolean) {
        row.addView(navButton(R.drawable.ic_nav_back, R.string.nav_back, autoHide) { NavActions.back(appCanSu, allowSuFallback) })
        row.addView(navButton(R.drawable.ic_nav_launcher, R.string.nav_launcher, autoHide) { system.launchLauncher(launcherPkg()) })
        row.addView(navButton(R.drawable.ic_nav_dashboard, R.string.nav_dashboard, autoHide) { system.endDream(); system.launchHome(dashboardPkg()) })
        if (hasRecents) row.addView(navButton(R.drawable.ic_nav_recents, R.string.nav_recents, autoHide) { NavActions.recents(appCanSu, allowSuFallback) })
        row.addView(navButton(R.drawable.ic_nav_reload, R.string.nav_reload, autoHide) { system.endDream(); system.reloadDashboard(dashboardPkg()) })
    }

    /** Narrow-panel control button: a single weight-1.0 icon that toggles a vertical pop-up slider for
     *  [kind] above it. Tap to open (re-tap to close); the slider drives brightness/volume live. */
    private fun sliderButton(icon: Int, description: Int, kind: Slider): View {
        val cell = iconCell(icon, description, 1f)
        cell.isClickable = true
        cell.setOnClickListener {
            if (sliderKind == kind) dismissSliderOnTap() else showSlider(kind, cell)
        }
        exposeAsButton(cell) { cell.performClick() }
        return cell
    }

    /** Show a vertical drag-slider for [kind] in its own overlay, centred above [anchor]. Outside-tap or a
     *  short idle timeout closes it. Only one is ever open (re-shows replace the previous). */
    private fun showSlider(kind: Slider, anchor: View) {
        dismissSlider()
        if (!canDraw()) return
        val level0 = when (kind) {
            Slider.BRIGHTNESS -> brightness.getCommanded().coerceIn(0, 255) / 255f
            Slider.VOLUME -> volume.getPercent() / 100f
        }
        val slider = VerticalSlider(level0) { lv ->
            when (kind) {
                Slider.BRIGHTNESS -> {
                    val level = (lv * 255).toInt().coerceIn(brightness.minVisibleLevel, 255)
                    onBrightnessChanged(level)
                    brightness.setBrightness(level)
                    onBrightnessApplied()
                }
                Slider.VOLUME -> { volume.setPercent((lv * 100).toInt()); onVolumeChanged() }
            }
            resetSliderTimeout()
        }
        slider.contentDescription = anchor.contentDescription
        val pad = dp(SLIDER_PAD_DP)
        val container = FrameLayout(context).apply {
            setPadding(pad, pad, pad, pad)
            background = roundedBg()
            addView(slider, FrameLayout.LayoutParams(dp(SLIDER_TRACK_W_DP) + 2 * pad, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            // Outside touch (FLAG_WATCH_OUTSIDE_TOUCH) closes; inside touches fall through to the slider.
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { dismissSliderOnTap(); true } else false }
        }
        val loc = IntArray(2); anchor.getLocationOnScreen(loc)
        val w = dp(SLIDER_TRACK_W_DP) + 4 * pad
        val lp = WindowManager.LayoutParams(
            w, dp(SLIDER_HEIGHT_DP), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                edgeLayout(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (loc[0] + anchor.width / 2 - w / 2).coerceAtLeast(0)
            y = dp(BAR_HEIGHT_DP) + dp(SLIDER_GAP_DP) - overscanRecovery.croppedPx
        }
        try {
            wm.addView(container, lp); sliderView = container; sliderKind = kind; resetSliderTimeout()
        } catch (e: Exception) {
            Log.w(TAG, "addView(slider) failed", e)
        }
    }

    private fun dismissSlider() {
        main.removeCallbacks(sliderHide)
        sliderView?.let { runCatching { wm.removeView(it) } }
        sliderView = null; sliderKind = null
    }

    private fun dismissSliderOnTap() {
        dismissSlider()
        if (appliedMode == MODE_SWIPE) scheduleHide()
    }

    private fun resetSliderTimeout() {
        // Touch and accessibility adjustments share the same idle deadline.
        if (appliedMode == MODE_SWIPE) scheduleHide()
        main.removeCallbacks(sliderHide)
        main.postDelayed(sliderHide, SLIDER_IDLE_MS)
    }

    /** Vertical fill-slider: a rounded track filled from the bottom to the current 0..1 [level]; drag
     *  anywhere on it to set the level, which calls [onLevel] live. */
    private inner class VerticalSlider(level0: Float, val onLevel: (Float) -> Unit) : View(context) {
        private var level = level0.coerceIn(0f, 1f)
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SLIDER_TRACK_COLOR }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val r = w / 2f
            c.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
            val top = (h * (1f - level)).coerceIn(0f, h)
            c.drawRoundRect(0f, top, w, h, r, r, fillPaint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (height > 0) moveTo(1f - e.y / height)
                }
                MotionEvent.ACTION_UP -> {
                    val end = if (height > 0) (1f - e.y / height).coerceIn(0f, 1f) else level
                    if (end != level) moveTo(end) else resetSliderTimeout()
                }
            }
            return true
        }

        private fun moveTo(next: Float) {
            level = next.coerceIn(0f, 1f)
            onLevel(level); invalidate()
        }

        // To a screen reader this is a SeekBar: its level as a percentage, and one step up or down.
        private fun percent(): Int = (level * 100).roundToInt()

        override fun getAccessibilityClassName(): CharSequence = SeekBar::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
                AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, 100f, percent().toFloat(),
            )
            if (level < 1f) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (level > 0f) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }

        override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
            super.onInitializeAccessibilityEvent(event)
            event.itemCount = 100
            event.currentItemIndex = percent()
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            val step = when (action) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> SLIDER_STEP
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -SLIDER_STEP
                else -> return super.performAccessibilityAction(action, arguments)
            }
            moveTo(level + step)
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)   // has the new level read out
            return true
        }
    }

    /** Rounded charcoal background for the slider pop-up: the bar's charcoal, but opaque, because over a
     *  light dashboard no track colour stands out from both a see-through pop-up and the white fill. */
    private fun roundedBg(): Drawable = android.graphics.drawable.GradientDrawable().apply {
        setColor(noticeWithAlpha(BAR_BG, 0xFF)); cornerRadius = dp(SLIDER_RADIUS_DP).toFloat()
    }

    /** Slide the bar down off the bottom edge, then remove it (swipe-reveal auto-hide). */
    private fun animateBarOut() {
        val b = bar ?: return
        b.animate().translationY(dp(BAR_HEIGHT_DP).toFloat()).setDuration(ANIM_MS)
            // Detach via detachBar (NOT removeBar) — calling animate().cancel() from inside the animator's
            // own end action re-applies the transform and flashes the bar back at its resting position for
            // a frame. detachBar hides-then-removes without cancelling, killing that flash.
            .withEndAction { detachBar(b) }.start()
    }

    /** Detach the bar view without touching its animator. Make it INVISIBLE before `removeView` so the
     *  window manager's final layout pass on removal can't draw it at its resting position for a frame. */
    private fun detachBar(b: View) {
        dismissSlider()   // a pop-up slider must never outlive its bar
        runCatching { b.visibility = View.INVISIBLE; wm.removeView(b) }
        if (bar === b) {
            bar = null
            brightLabel = null
            volLabel = null
        }
    }

    private fun addStrip(): Boolean {
        if (strip != null) return true
        if (!canDraw()) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not held (no root to grant it, or turned off); navbar suppressed")
            return false
        }
        val edge = View(context)
        // lp is declared before the touch listener so the listener can capture it for the
        // FLAG_NOT_TOUCHABLE trick used to re-inject taps (see ACTION_UP handling below).
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            dp(STRIP_HEIGHT_DP),
            overlayType(),
            0,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            // A window that is not focusable is ordered above the input method unless it also carries
            // FLAG_ALT_FOCUSABLE_IM. Without it the strip sat over the keyboard's bottom row in every app
            // (android #211; a Sonoff NSPanel on Android 8.1: strip layer 121005, keyboard 22005) and re-injected
            // each key tap through root, late and out of order. With it the keyboard covers the strip.
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        // Consume the whole gesture (return true for all events) so the dashboard WebView doesn't
        // receive partial swipes — returning false on MOVE previously let an off-screen-origin swipe-up
        // scroll the dashboard while also revealing the bar. Touches above the strip still pass through
        // normally (they're outside this window's bounds).
        // Reveal is gated on a genuine upward swipe (≥ SWIPE_MIN_DP travel) so taps don't accidentally
        // pop the bar up. Taps consumed by the strip are re-injected through root or accessibility: the
        // strip is briefly flagged FLAG_NOT_TOUCHABLE so the tap reaches the app behind it rather than
        // looping back to the strip itself.
        var downX = 0f; var downY = 0f; var swiped = false
        val tapToken = AtomicLong()
        edge.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; swiped = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!swiped && downY - e.rawY >= dp(SWIPE_MIN_DP)) { swiped = true; reveal() }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!swiped) {
                        val x = downX.toInt(); val y = downY.toInt()
                        val token = tapToken.incrementAndGet()
                        // Pause strip touchability so the re-injected tap routes to the window behind
                        // instead of back to the strip. Restored after the routed tap completes.
                        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        runCatching { wm.updateViewLayout(edge, lp) }
                        submitNavWork(
                            action = { NavActions.tap(appCanSu, x.toFloat(), y.toFloat(), allowSuFallback) },
                            finish = {
                                if (!isClosed() && tapToken.get() == token) {
                                    main.post {
                                        if (!isClosed() && tapToken.get() == token && strip === edge && mode == MODE_SWIPE) {
                                            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                                            runCatching { wm.updateViewLayout(edge, lp) }
                                        }
                                    }
                                }
                            },
                        )
                    }
                    true
                }
                else -> true
            }
        }
        // A switch or screen reader cannot swipe: the strip is its button for the bar.
        exposeAsButton(edge, R.string.nav_show) { reveal(ACCESSIBLE_HIDE_MS) }
        try {
            wm.addView(edge, lp)
            strip = edge
            return true
        } catch (e: Exception) {
            Log.w(TAG, "addView(strip) failed", e)
            return false
        }
    }

    /** Swipe-reveal: show the bar over the strip, schedule auto-hide. If a slide-out is in flight,
     *  cancel it and snap back to fully shown. */
    private fun reveal(hideAfterMs: Long = AUTO_HIDE_MS) {
        this.hideAfterMs = hideAfterMs
        val b = bar
        if (b == null) {
            addBar(autoHide = true)
        } else {
            b.animate().cancel()
            b.translationY = 0f
            scheduleHide()
        }
    }

    private fun scheduleHide() {
        main.removeCallbacks(hideRunnable)
        main.postDelayed(hideRunnable, hideAfterMs)
    }

    /** Tear down the bar immediately (mode change). Cancels any in-flight slide first — safe here since
     *  it's an external call, not the animator's own end action — then detaches. */
    private fun removeBar() {
        bar?.let { b -> runCatching { b.animate().cancel() }; detachBar(b) }
    }

    /** Live "NN%" readout placed between a ±-pair on wide panels. */
    private fun valueLabel(): TextView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        typeface = PanelFont.regular(context)
        gravity = Gravity.CENTER
        minWidth = dp(VALUE_LABEL_MIN_W_DP)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, TIGHTEN)
    }

    internal fun updateBrightLabel(level: Int = brightness.getCommanded()) {
        brightLabel?.text = "${(level.coerceAtLeast(0) * 100 + 127) / 255}%"
    }

    private fun updateVolLabel() {
        volLabel?.text = "${volume.getPercent()}%"
    }

    /** Current display width in dp (rotation-aware) — gates the value readout. */
    private fun widthDp(): Int = context.resources.displayMetrics.let {
        (it.widthPixels / it.density).toInt()
    }

    private fun removeStrip() {
        strip?.let { runCatching { wm.removeView(it) } }
        strip = null
    }

    /** A weighted cell holding a FIXED-size, centred icon. The cell [weight] controls spacing (nav = 1.0
     *  baseline; triple members = [TIGHTEN] → narrower cells, tighter spacing), but the icon itself is a
     *  constant [ICON_SIZE_DP] regardless of cell width — so triple icons render the same size as nav
     *  icons even when their cells are narrow (otherwise FIT_CENTER shrinks them on narrow panels). */
    private fun iconCell(icon: Int, description: Int, weight: Float): FrameLayout {
        val iv = ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(ICON_SIZE_DP), dp(ICON_SIZE_DP), Gravity.CENTER)
        }
        return FrameLayout(context).apply {
            contentDescription = context.nativeString(description)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            // Instant press highlight on touch-down — the action itself (esp. Back/Recents via su) can
            // lag ~200-300ms, so without this a tap reads as "nothing happened". Shows on touch-down for
            // clickable nav buttons automatically; repeatButton sets isPressed for the ±-buttons.
            foreground = pressHighlight()
            addView(iv)
        }
    }

    /** Transparent normally, a translucent flash while pressed. No theme needed (overlay isn't themed). */
    private fun pressHighlight(): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(PRESS_TINT))
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }

    /** Weighted flexible gap — the reclaimed width either side of a tightened triple keeps the group
     *  centred in its slot so nav spacing stays at the default. */
    private fun spacer(weight: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
    }

    /** Single-tap nav button — weight 1.0, spread evenly across the bar (unchanged baseline). The press
     *  highlight is held from touch-down until [action] (a slow su / activity call, run off the UI
     *  thread, once the finger lifts) completes, with a [PRESS_SHOWN_MIN_MS] floor, so the tap stays
     *  acknowledged during the lag. */
    private fun navButton(icon: Int, description: Int, autoHide: Boolean, action: () -> Unit): View {
        val iv = iconCell(icon, description, 1f)
        val pressToken = AtomicLong()
        fun press() {
            iv.isPressed = true
            if (autoHide) scheduleHide()
            val token = pressToken.incrementAndGet()
            val t0 = SystemClock.uptimeMillis()
            submitNavWork(
                action = action,
                finish = finish@{
                    if (isClosed() || pressToken.get() != token) return@finish
                    val hold = (PRESS_SHOWN_MIN_MS - (SystemClock.uptimeMillis() - t0)).coerceAtLeast(0L)
                    main.postDelayed({
                        if (!isClosed() && pressToken.get() == token && iv.isAttachedToWindow) {
                            iv.isPressed = false
                        }
                    }, hold)
                },
            )
        }
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val tap = ReleaseTap(
            highlight = { on ->
                pressToken.incrementAndGet() // an earlier action finishing must not clear this press
                iv.isPressed = on
                if (autoHide) { if (on) main.removeCallbacks(hideRunnable) else scheduleHide() }
            },
            act = ::press,
        )
        iv.setOnTouchListener { _, e ->
            tap.touch(e.actionMasked, e.x >= -slop && e.y >= -slop && e.x < iv.width + slop && e.y < iv.height + slop)
            true
        }
        exposeAsButton(iv, click = ::press)
        return iv
    }

    /** Press-and-hold triple button (weight [TIGHTEN]): [step] fires on touch-down, then repeats while
     *  held (volume / brightness ramping). Pauses auto-hide for the duration of the press. */
    private fun repeatButton(icon: Int, description: Int, autoHide: Boolean, step: () -> Unit): View {
        val iv = iconCell(icon, description, TIGHTEN)
        val repeater = object : Runnable {
            override fun run() {
                if (isClosed() || !iv.isPressed || !iv.isAttachedToWindow) {
                    repeaters.remove(this)
                    return
                }
                step()
                main.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        iv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    iv.isPressed = true   // show the press highlight (we consume the event below)
                    if (autoHide) main.removeCallbacks(hideRunnable) // don't hide mid-hold
                    step()
                    repeaters.add(repeater)
                    main.postDelayed(repeater, REPEAT_DELAY_MS)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    iv.isPressed = false
                    main.removeCallbacks(repeater)
                    repeaters.remove(repeater)
                    if (autoHide) scheduleHide()
                    true
                }
                else -> false
            }
        }
        exposeAsButton(iv) {
            if (autoHide) scheduleHide()
            step()
        }
        return iv
    }

    /** Vertical divider between button groups (shorter than the bar height, centred). The wide
     *  side margins also push the groups apart so the ±-pairs cluster visibly tighter. */
    private fun separator(): View = View(context).apply {
        setBackgroundColor(SEP_COLOR)
        layoutParams = LinearLayout.LayoutParams(dp(SEP_WIDTH_DP), dp(SEP_HEIGHT_DP)).apply {
            gravity = Gravity.CENTER_VERTICAL
            val m = dp(SEP_MARGIN_DP); leftMargin = m; rightMargin = m
        }
    }

    /** One Brightness+ or Brightness− press, for a gesture bound to it; the bar need not be showing. */
    internal fun stepBrightness(up: Boolean) = stepBrightness(if (up) BRIGHT_STEP else -BRIGHT_STEP)

    /** Step screen brightness by [delta] (of 0–255), floored at [BrightnessController.minVisibleLevel] so the screen never goes black. */
    private fun stepBrightness(delta: Int) {
        val cur = brightness.getCommanded().let { if (it < 0) 128 else it }
        val level = (cur + delta).coerceIn(brightness.minVisibleLevel, 255)
        onBrightnessChanged(level)
        brightness.setBrightness(level)
        onBrightnessApplied()
    }

    // --- permission ---

    private fun canDraw(): Boolean = overlayHeld()

    /**
     * Without the overlay the bar cannot be drawn, and on a panel whose only way to Android Settings is
     * this bar (a Meta Portal) nothing else leads to the permission. Arm the dashboard's swipe instead:
     * it opens Android's "Display over other apps" page for this app from the foreground dashboard, and
     * once the permission is held the same swipe applies the wanted mode and shows the bar.
     */
    private fun offerOverlayPermission(work: ModeWork) = synchronized(lifecycleLock) {
        if (isCurrentLocked(work)) BuiltinDashboard.setNavbarRevealHandler(::onSwipe)
    }

    /** The dashboard's bottom-edge swipe, also when the permission was revoked after the bar was set up. */
    private fun onSwipe(accessible: Boolean) {
        val hideAfterMs = if (accessible) ACCESSIBLE_HIDE_MS else AUTO_HIDE_MS
        val revealSwipeBar = { main.post { if (!isClosed() && appliedMode == MODE_SWIPE) reveal(hideAfterMs) } }
        when {
            !canDraw() -> openOverlaySettings()
            appliedMode == MODE_SWIPE -> revealSwipeBar()
            else -> applyAsync(mode).thenAccept { if (it.status == NavbarModeApplyStatus.APPLIED) revealSwipeBar() }
        }
    }

    private fun openOverlaySettings() {
        val page = Uri.parse("package:${context.packageName}")
        val opened = listOf(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .any { action ->
                runCatching {
                    context.startActivity(Intent(action, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
            }
        if (!opened) Log.w(TAG, "no Android page to grant the overlay permission; navbar stays hidden")
    }

    /** Grant `SYSTEM_ALERT_WINDOW` via root appops only while it is unset (panels have no UI flow); an
     *  owner's deny is kept. */
    private fun ensureOverlayPermission(): Boolean =
        OwnOverlayPermission.ensure(context.packageName, overlayRoot, ::canDraw, TAG)

    private fun applyOwnedOverscan(heightDp: Int): Boolean = synchronized(overscanApplyLock) {
        overscanRecovery.applyBottom(dp(heightDp))
    }

    private fun resetOverscanForCleanup(): Boolean = synchronized(overscanApplyLock) {
        val recovered = overscanRecovery.resetAndVerify()
        if (!recovered) Log.w(TAG, "navbar overscan reset remains pending for the next process")
        return recovered
    }

    /** Close all future platform/overlay mutation admission without performing blocking root work. */
    fun closeAdmission() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            generation += 1
            navGeneration += 1
            mode = MODE_OFF
            BuiltinDashboard.setNavbarRevealHandler(null)
            OwnScreenForeground.setListener(null)
            unregisterVolumeReceiverLocked()
            navDispatcher.close()
        }
    }

    /** Reset any display overscan set by this controller. Call from the service's onDestroy so the
     *  reserved bottom margin doesn't persist after ha-paneld stops. */
    fun cleanup() {
        closeAdmission()
        val admission = synchronized(lifecycleLock) {
            if (cleanupSubmitted) return
            cleanupSubmitted = true
            modeDispatcher.submit(ModeWork(generation, MODE_OFF, cleanup = true))
        }
        recordAdmission(FeatureCostOperation.NAVBAR_MODE_APPLY, admission, modeDispatcher.pendingCount())
        main.post { tearDownViews() }
        val deadline = SystemClock.uptimeMillis() + CLEANUP_DRAIN_MS
        val actionGate = navActionGate.writeLock()
        val actionDrained = runCatching {
            actionGate.tryLock(remainingCleanupMs(deadline), TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (actionDrained) actionGate.unlock()
        else Log.w(TAG, "navbar action did not drain within ${CLEANUP_DRAIN_MS}ms")
        val navDrained = navDispatcher.awaitTermination(remainingCleanupMs(deadline))
        if (!navDrained) Log.w(TAG, "navbar action worker did not terminate before cleanup deadline")
        val modeDrained = modeDispatcher.awaitTermination(remainingCleanupMs(deadline))
        if (!modeDrained) Log.w(TAG, "navbar mode cleanup did not finish before cleanup deadline")
    }

    /**
     * Process-exit proof for persistent overscan. Never races a late mode mutation: cleanup first closes
     * admission, and this remains false until its sole platform worker has really terminated.
     */
    fun recoverPersistentState(): Boolean {
        if (!appCanSu && !overscanRecovery.isArmed()) return true
        if (!synchronized(lifecycleLock) { closed && cleanupSubmitted }) return false
        if (!modeDispatcher.awaitTermination(0L)) return false
        return resetOverscanForCleanup()
    }

    private fun remainingCleanupMs(deadline: Long): Long =
        (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L)

    private fun tearDownViews() {
        main.removeCallbacks(hideRunnable)
        main.removeCallbacks(sliderHide)
        repeaters.forEach(main::removeCallbacks)
        repeaters.clear()
        dismissSlider()
        removeBar()
        removeStrip()
    }

    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    /**
     * The bar and its slider measure from the glass. Always on crops the bottom of the display with
     * `wm overscan`, and Android 8.1 lays an overlay out inside the cropped area and clamps it there (it
     * honours FLAG_LAYOUT_IN_OVERSCAN only for application windows), so the bar floated a bar-height up
     * over an empty band. While this app holds a crop, the bar drops by it ([overscanRecovery] croppedPx
     * as a negative y) and asks for no limits so the drop is not clamped away; otherwise nothing changes.
     */
    private fun edgeLayout(): Int =
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            if (overscanRecovery.croppedPx > 0) WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS else 0

    private fun dp(v: Int): Int = PanelTokens.dp(v, context.resources.displayMetrics.density)

    private fun normalise(m: String): String =
        MODES.firstOrNull { it.equals(m.trim().trim('"'), ignoreCase = true) } ?: MODE_OFF

    companion object {
        private const val TAG = "ha-paneld/navbar"
        // AudioManager.VOLUME_CHANGED_ACTION is @hide — use the string literal directly.
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        const val MODE_OFF = "Off"
        const val MODE_ALWAYS = "Always on"
        const val MODE_SWIPE = "Swipe reveal"
        const val MODE_NATIVE = "Native"
        val MODES = listOf(MODE_OFF, MODE_ALWAYS, MODE_SWIPE, MODE_NATIVE)

        /** Modes whose bar this app draws, and which therefore need `SYSTEM_ALERT_WINDOW`. `Off` and
         *  `Native` both draw nothing; only these two justify an overlay-permission warning. */
        val OVERLAY_MODES = setOf(MODE_ALWAYS, MODE_SWIPE)

        private const val BAR_HEIGHT_DP = 56   // taller so the icons read at a glance
        // Swipe-reveal capture zone + threshold. Canonical values live in [BottomSwipeDetector] so the
        // overlay strip (this) and the built-in renderer's in-activity detector can't drift. (12→28→48:
        // a fast off-screen swipe-up's DOWN sometimes landed above a thinner strip, so the dashboard
        // caught it and scrolled.)
        private const val STRIP_HEIGHT_DP = BottomSwipeDetector.BAND_DP
        private const val SWIPE_MIN_DP = BottomSwipeDetector.MIN_TRAVEL_DP
        private const val PRESS_SHOWN_MIN_MS = 350L  // min press-highlight visible time (bridges su latency)
        private const val CLEANUP_DRAIN_MS = 4_000L
        private const val MAIN_ACK_TIMEOUT_MS = 2_000L
        private const val OVERSCAN_RECOVERY_FILE = "navbar-overscan-reset-pending"
        private const val OVERSCAN_OUTPUT_BYTES = 1L shl 20 // two whole dumpsys reports
        private const val ICON_SIZE_DP = 30    // fixed icon size, centred in its cell (uniform across all buttons)
        private const val TIGHTEN = 0.65f      // triple-member cell weight vs nav's 1.0 → ~35% tighter spacing
        private val BAR_BG = PanelTokens.Overlay.NAVBAR_BAR
        private val PRESS_TINT = PanelTokens.Overlay.NAVBAR_PRESS
        private const val ACCESSIBLE_HIDE_MS = 30_000L // opened by a switch or screen reader, which need longer to reach a button
        private const val AUTO_HIDE_MS = 5000L  // +25% over 4000 — 4s felt too brief in use
        private const val ANIM_MS = 220L       // swipe-reveal slide in/out duration
        private const val VALUE_WIDTH_THRESHOLD_DP = 600 // wide panels (TPA10) get the % readout; square NSPanels don't
        private const val VALUE_LABEL_MIN_W_DP = 42
        private const val BRIGHT_STEP = 32     // brightness (0–255) per tap ≈ 12.5%
        private const val REPEAT_DELAY_MS = 400L     // hold this long before ramping starts
        private const val REPEAT_INTERVAL_MS = 120L  // then step every this often while held
        private val SEP_COLOR = PanelTokens.Overlay.NAVBAR_SEPARATOR
        private const val SEP_WIDTH_DP = 2
        private const val SEP_HEIGHT_DP = 30
        private const val SEP_MARGIN_DP = 7          // gap each side of the group divider

        // Narrow-panel pop-up slider (brightness/volume).
        private const val SLIDER_HEIGHT_DP = 170     // total pop-up height above the bar
        private const val SLIDER_TRACK_W_DP = 14     // the draggable track width
        private const val SLIDER_PAD_DP = 10         // padding inside the rounded pop-up
        private const val SLIDER_GAP_DP = 6          // gap between the pop-up and the bar's top edge
        private const val SLIDER_RADIUS_DP = 14
        private const val SLIDER_STEP = 0.1f         // one accessibility step up or down
        private const val SLIDER_IDLE_MS = 3000L     // auto-close after this long with no interaction
        private val SLIDER_TRACK_COLOR = PanelTokens.Overlay.NAVBAR_SLIDER_TRACK
    }
}

/** Marker-backed ownership and affirmative readback for persistent display overscan. */
/** Whether this platform implements the `wm overscan` subcommand the display crop depends on. */
internal enum class OverscanSupport {
    /** The subcommand exists; a crop can be applied and must therefore be recoverable. */
    SUPPORTED,

    /** The subcommand does not exist, so no crop can ever have been applied on this device. Modern
     *  AOSP removed it: an rk3576 Android 14 panel answers `Unknown command: overscan`. */
    UNIMPLEMENTED,

    /** The probe could not run — typically root is not available right now. Says nothing about the
     *  platform, so it must never be read as "no crop exists". */
    UNKNOWN,
}

internal class NavbarOverscanRecovery(
    private val marker: DurableRecoveryMarker,
    private val run: (String) -> Boolean,
    private val runOutput: (String) -> String?,
) {
    /** Cached once conclusive. A platform cannot gain or lose a shell subcommand without an OS change,
     *  which would restart this process, so a definite answer is permanent for its lifetime. */
    @Volatile private var cachedSupport: OverscanSupport? = null

    fun isArmed(): Boolean = marker.isArmed()

    /** The crop this process applied and still holds, in pixels; zero when it holds none. */
    @Volatile var croppedPx = 0
        private set

    /** Zero a crop no marker owns. The support probe writes a zero crop, so running it is the clear, and
     *  its cache makes that once per process: a definite answer is kept, while an unknown one (root not
     *  ready yet) is tried again at the next mode change. */
    fun clearUnowned() {
        if (!marker.isArmed()) support()
    }

    /**
     * Probe whether the crop command exists.
     *
     * [runOutput] discards output whenever the shell exits non-zero, and `wm` exits non-zero for an
     * unknown subcommand, so a bare invocation cannot distinguish "this platform has no overscan" from
     * "root is unavailable". The probe therefore carries the inner command's own status out in its
     * payload rather than letting the shell's exit status stand for it. Setting the crop to zero is a
     * safe probe because both callers want no crop at that moment: the reset path is asking for exactly
     * this, and the apply path overwrites it with the real height immediately afterwards.
     *
     * Only a definite answer is cached. An unrecognised failure is [OverscanSupport.UNKNOWN] and must
     * stay re-probeable — caching it would be the same fail-open shape this class exists to remove.
     */
    internal fun support(): OverscanSupport {
        cachedSupport?.let { return it }
        val output = runOutput(SUPPORT_PROBE) ?: return OverscanSupport.UNKNOWN
        val resolved = classifySupport(output)
        if (resolved != OverscanSupport.UNKNOWN) cachedSupport = resolved
        return resolved
    }

    fun applyBottom(bottomPx: Int): Boolean {
        val bottom = bottomPx.coerceAtLeast(0)
        if (bottom == 0) return resetAndVerify()
        // Arming records that a crop may exist and must be undone. Doing that for a command the platform
        // cannot run is what wedged the controller: the marker could never clear, so every later mode
        // change — including the one back to Off — took the reset path and failed there forever. Where no
        // crop is possible, report success and let the bar simply overlay the bottom of the content; the
        // crop is cosmetic, and a drawn bar is far better than a navbar setting that can never change.
        if (support() != OverscanSupport.SUPPORTED) return true
        if (!marker.arm()) return false
        return run("wm overscan 0,0,0,$bottom").also { if (it) croppedPx = bottom }
    }

    fun resetAndVerify(): Boolean {
        if (!marker.isArmed()) return true
        // A marker left behind on a platform with no overscan command describes a crop that cannot exist.
        // Clear it instead of re-running a command that can never succeed. UNKNOWN deliberately falls
        // through to the real readback: an unavailable root shell is not evidence that nothing is cropped.
        if (support() == OverscanSupport.UNIMPLEMENTED) return marker.recoverIfArmed { true }
        return marker.recoverIfArmed {
            displayOverscanIsZero(runOutput(RESET_AND_READBACK))
        }.also { if (it) croppedPx = 0 }
    }

    companion object {
        internal const val RESET_AND_READBACK =
            "wm overscan 0,0,0,0 && dumpsys display && dumpsys window policy"

        /** Emitted by [SUPPORT_PROBE] carrying the crop command's own exit status. The shell's status
         *  cannot serve: it has to stay zero for [runOutput] to hand back any payload at all. */
        internal const val RC_MARKER = "hapaneld-overscan-rc"

        /** Runs the exact command the crop uses, then reports that command's status inside the output. */
        internal const val SUPPORT_PROBE = "wm overscan 0,0,0,0 2>&1; echo " + RC_MARKER + "=\$?"

        /**
         * Classify one probe payload.
         *
         * `SUPPORTED` requires positive evidence — the crop command itself reported success. Everything
         * else is a failure, and only an explicit unknown-subcommand reply proves the platform lacks it.
         * A denied permission, a missing `wm` binary, a dead window service, a differently worded refusal
         * or a truncated payload are all indeterminate: they must not license arming the durable marker,
         * and they must not license clearing one either.
         */
        internal fun classifySupport(output: String): OverscanSupport {
            val status = RC_LINE.find(output)?.groupValues?.get(1)?.toIntOrNull()
                ?: return OverscanSupport.UNKNOWN
            if (status == 0) return OverscanSupport.SUPPORTED
            if (UNKNOWN_COMMAND.containsMatchIn(output)) return OverscanSupport.UNIMPLEMENTED
            return OverscanSupport.UNKNOWN
        }

        private val RC_LINE = Regex(Regex.escape(RC_MARKER) + "=(-?\\d+)")
        private val UNKNOWN_COMMAND = Regex("unknown command", RegexOption.IGNORE_CASE)

        internal fun displayOverscanIsZero(output: String?): Boolean {
            // Android 8.1 lists a PhysicalDisplayInfo, then the base DisplayInfo, then the override one.
            // Only the override carries the crop: the first line had no size to read, so a reset could
            // never verify and the bar could not leave Always on, and the base line would hide the crop.
            val displayInfos = output.orEmpty().lineSequence()
                .filter { line -> line.contains("DisplayInfo{") && REAL_SIZE.containsMatchIn(line) }
                .toList()
            val displayInfo = displayInfos.firstOrNull { it.contains("mOverrideDisplayInfo=") }
                ?: displayInfos.firstOrNull()
                ?: return false
            val real = REAL_SIZE.find(displayInfo) ?: return false
            val policy = OVERSCAN_SCREEN.find(output.orEmpty()) ?: return false
            val explicitOverscan = OVERSCAN.find(displayInfo)
            if (explicitOverscan != null && explicitOverscan.groupValues.drop(1).any { it.toIntOrNull() != 0 }) {
                return false
            }
            val realWidth = real.groupValues[1].toIntOrNull() ?: return false
            val realHeight = real.groupValues[2].toIntOrNull() ?: return false
            val left = policy.groupValues[1].toIntOrNull() ?: return false
            val top = policy.groupValues[2].toIntOrNull() ?: return false
            val width = policy.groupValues[3].toIntOrNull() ?: return false
            val height = policy.groupValues[4].toIntOrNull() ?: return false
            return left == 0 && top == 0 && width == realWidth && height == realHeight
        }

        private val OVERSCAN = Regex(
            "overscan\\s*\\((-?\\d+),(-?\\d+),(-?\\d+),(-?\\d+)\\)",
            RegexOption.IGNORE_CASE,
        )
        private val REAL_SIZE = Regex("\\breal\\s+(\\d+)\\s*x\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private val OVERSCAN_SCREEN = Regex(
            "mOverscanScreen=\\((-?\\d+),(-?\\d+)\\)\\s+(\\d+)x(\\d+)",
            RegexOption.IGNORE_CASE,
        )
    }
}

/** A tap that acts when the finger lifts on the button, and is called off by sliding away from it. */
internal class ReleaseTap(private val highlight: (Boolean) -> Unit, private val act: () -> Unit) {
    private var held = false

    fun touch(action: Int, inside: Boolean) {
        when (action) {
            MotionEvent.ACTION_DOWN -> { held = true; highlight(true) }
            MotionEvent.ACTION_MOVE -> if (!inside) release()
            MotionEvent.ACTION_UP -> if (held && inside) { held = false; act() } else release()
            MotionEvent.ACTION_CANCEL -> release()
        }
    }

    private fun release() {
        if (held) { held = false; highlight(false) }
    }
}

/** Tell accessibility services [cell] is a button they can press, which runs [click]. Beside the touch
 *  handling, never through it: a clickable view would change how a finger's press is tracked.
 *  [label] names a cell that shows nothing, in the panel's language at the time it is read. */
internal fun exposeAsButton(cell: View, @StringRes label: Int? = null, click: () -> Unit) {
    // Android leaves out a view that has no description of its own.
    if (label != null) cell.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    cell.setAccessibilityDelegate(object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
            if (label != null) info.contentDescription = host.context.nativeString(label)
            info.isClickable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            if (action != AccessibilityNodeInfo.ACTION_CLICK) return super.performAccessibilityAction(host, action, args)
            click()
            return true
        }
    })
}
