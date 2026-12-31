package io.panelassistant.android.control

import android.util.Log
import android.view.KeyEvent
import io.panelassistant.android.input.PanelAccessibilityService
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.AccessibilityTapResult
import io.panelassistant.android.platform.BuiltinDashboardSnapshot
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DashboardSnapshotCapture
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.HelperClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Live routing for interactive operations whose usable transport can differ from profile metadata.
 * The active profile's `appCanSu` value orders attempts only: known su panels try root first, while sandboxed
 * profiles try the helper or accessibility service first. An operation-level failure always falls
 * through to the other safe route.
 *
 * Screenshot deliberately keeps the helper's raw-byte protocol: empty bytes/EOF are failure, not a
 * textual `ERR` reply. A non-empty byte stream is accepted exactly as it was by the HTTP endpoint.
 * The accessibility capture (Android 11+) comes after both root routes, followed by an in-app
 * `PixelCopy` dashboard window snapshot (API 26+) when the built-in dashboard is foreground, so a
 * panel with root, the helper, or Android 11+ accessibility captures full-display exactly as before
 * while rootless API 26–29 panels still get a live dashboard snapshot.
 */
internal class InteractiveController(
    private val canSu: Boolean,
    private val root: RootShell = Su,
    private val daemon: Daemon = HelperClient,
    private val accessibility: AccessibilityActions = PanelAccessibilityService,
    private val dashboardSnapshot: DashboardSnapshotCapture = BuiltinDashboardSnapshot(),
    private val allowSuFallback: Boolean = true,
    /** Android's own display sleeps. A capture then succeeds with a blank picture, so it counts as none. */
    private val displayAsleep: () -> Boolean = { false },
    private val log: (String) -> Unit = { Log.w(TAG, it) },
) {
    private val screenshotLock = ReentrantLock(true)

    /** Causes of a missing picture already logged; a picture that succeeds clears them. */
    private val loggedFailures = ConcurrentHashMap.newKeySet<String>()

    fun screenshot(waitForInFlightMs: Long = 0L): ByteArray? = screenshotWithRoute(waitForInFlightMs)?.value

    /**
     * Capture one screenshot and retain the route that supplied it. Ordinary screenshot requests keep
     * the historical fail-fast single-flight behavior. A tap-and-capture request may wait behind the
     * one capture already in progress so an unrelated Dashboard refresh cannot consume its post-tap
     * frame.
     */
    fun screenshotWithRoute(waitForInFlightMs: Long = 0L): RoutedValue<ByteArray>? {
        return withScreenshotLock(waitForInFlightMs) {
            val su = ValueAttempt(PrivilegeRoute.SU) {
                root.runBytesBounded("screencap -p", MAX_SCREENSHOT_BYTES)
                    ?.takeUnless { it.isEmpty() }
            }
            val helper = ValueAttempt(PrivilegeRoute.DAEMON) {
                daemon.sendBytesBounded("SCREENCAP", MAX_SCREENSHOT_BYTES)
                    ?.takeUnless { it.isEmpty() }
            }
            val accessibility = accessibilityCapture()
            val snapshot = dashboardSnapshotCapture()
            if (canSu) capture(su, helper, accessibility, snapshot)
            else if (allowSuFallback) capture(helper, su, accessibility, snapshot)
            else capture(helper, accessibility, snapshot)
        }
    }

    /** Try [attempts] in order. When none gives a picture, log the routes and how long each took, once for
     * each set of routes until a picture succeeds, so a polling reader cannot fill the log. */
    private fun capture(vararg attempts: ValueAttempt<ByteArray>): RoutedValue<ByteArray>? {
        if (displayAsleep()) return null
        val tried = mutableListOf<String>()
        val timed = attempts.map { attempt ->
            ValueAttempt(attempt.route) {
                val startedNs = System.nanoTime()
                attempt.execute().also { tried += "${attempt.route} ${(System.nanoTime() - startedNs) / 1_000_000} ms" }
            }
        }
        val picture = ShortOperationRouter.value(*timed.toTypedArray())
        if (displayAsleep()) return null
        if (picture != null) loggedFailures.clear()
        else logFailure(cause = attempts.joinToString { it.route.name }, detail = tried.joinToString())
        return picture
    }

    private fun logFailure(cause: String, detail: String = cause) {
        if (loggedFailures.add(cause)) log("no picture of the screen: $detail")
    }

    /** Whether any capture route can serve a screenshot on this panel. [rootReady] is only what this process
     * has already seen, so after an app start a profile known to have su is asked rather than ruled out. */
    fun screenshotReady(rootReady: Boolean): Boolean =
        rootReady || canSu || accessibility.canScreenshot() || dashboardSnapshot.canOffer()

    private fun accessibilityCapture() = ValueAttempt(PrivilegeRoute.ACCESSIBILITY) {
        accessibility.screenshot(ACCESSIBILITY_CAPTURE_TIMEOUT_MS)?.takeUnless { it.isEmpty() }
    }

    private fun dashboardSnapshotCapture() = ValueAttempt(PrivilegeRoute.APP) {
        if (!dashboardSnapshot.canCapture()) null
        else dashboardSnapshot.capturePng(ACCESSIBILITY_CAPTURE_TIMEOUT_MS)?.takeUnless { it.isEmpty() }
    }

    /** One post-tap capture route. Unlike the general screenshot endpoint, this cannot multiply the
     * combined operation's completion time by falling through several privileged transports. A panel
     * without su uses accessibility capture (API 30+) or an in-app dashboard snapshot (API 26+) only
     * when no helper answers. */
    fun screenshotOnceWithRoute(waitForInFlightMs: Long): RoutedValue<ByteArray>? =
        withScreenshotLock(waitForInFlightMs) {
            val attempt = if (canSu) {
                ValueAttempt(PrivilegeRoute.SU) {
                    root.runBytesBounded("screencap -p", MAX_SCREENSHOT_BYTES)
                        ?.takeUnless { it.isEmpty() }
                }
            } else if (accessibility.canScreenshot() && !daemon.available()) {
                accessibilityCapture()
            } else if (dashboardSnapshot.canCapture() && !daemon.available()) {
                dashboardSnapshotCapture()
            } else {
                ValueAttempt(PrivilegeRoute.DAEMON) {
                    daemon.sendBytesBounded("SCREENCAP", MAX_SCREENSHOT_BYTES)
                        ?.takeUnless { it.isEmpty() }
                }
            }
            capture(attempt)
        }

    private inline fun <T> withScreenshotLock(waitForInFlightMs: Long, block: () -> T): T? {
        val acquired = try {
            screenshotLock.tryLock(waitForInFlightMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            logFailure("an earlier picture is still being taken")
            return null
        }
        return try {
            block()
        } finally {
            screenshotLock.unlock()
        }
    }

    private fun suAllowed(): Boolean = canSu || allowSuFallback

    /** Whether a screenshot route is available on this panel: root, the helper, accessibility capture,
     *  or stable in-app dashboard snapshot support (actual PixelCopy capture stays foreground-gated). */
    fun canView(builtinDashboard: Boolean): Boolean =
        displayCaptureReady() || dashboardSnapshot.canOffer(builtinDashboard)

    /** [canView] as of now: a panel that can only copy its own dashboard window needs that window in front. */
    fun canCapture(): Boolean = displayCaptureReady() || dashboardSnapshot.canCapture()

    private fun displayCaptureReady(): Boolean =
        (suAllowed() && root.observedUsable()) || accessibility.canScreenshot() || daemon.available()

    /** Whether the one route [tapOnceWithRoute] uses is live: su on a su profile, otherwise the accessibility service. */
    fun canControl(): Boolean = if (canSu) root.observedUsable() else accessibility.connected()

    /** Whether a route [back] uses is live: the accessibility service is connected, or su is known to
     *  answer. Read on every reconcile, so it never starts su itself. */
    fun canBack(): Boolean = accessibility.connected() || (suAllowed() && root.observedUsable())

    fun back(): Boolean = navigate(
        rootCommand = "input keyevent ${KeyEvent.KEYCODE_BACK}",
        accessibilityAction = accessibility::back,
    )

    fun recents(): Boolean = navigate(
        rootCommand = "input keyevent ${KeyEvent.KEYCODE_APP_SWITCH}",
        accessibilityAction = accessibility::recents,
    )

    fun tap(x: Float, y: Float): Boolean = tapWithRoute(x, y) != null

    fun tapWithRoute(x: Float, y: Float): PrivilegeRoute? {
        if (!validCoordinates(x, y)) return null
        val xi = x.toInt()
        val yi = y.toInt()
        return issuingTap {
            routeInput(
                su = { root.run("input tap $xi $yi") },
                accessibility = { accessibility.tap(xi, yi) },
            )
        }
    }

    /** Select one input transport and make one side-effecting attempt. This deliberately gives up
     * fallback availability: a timeout after submission is ambiguous and must never inject again. */
    fun tapOnceWithRoute(x: Float, y: Float): PrivilegeRoute? {
        if (!validCoordinates(x, y)) return null
        val xi = x.toInt()
        val yi = y.toInt()
        val attempt = if (canSu) {
            EffectAttempt(PrivilegeRoute.SU) { root.runSingleAttempt("input tap $xi $yi") }
        } else {
            EffectAttempt(PrivilegeRoute.ACCESSIBILITY) { accessibility.tap(xi, yi) }
        }
        return issuingTap { ShortOperationRouter.effect(attempt) }
    }

    /**
     * Replay one tap from the bottom overlay strip over another app. Uses the accessibility service
     * first whenever it is connected, falling back to a single root attempt only when accessibility is
     * disconnected or refused the gesture before dispatch. An accepted-but-unconfirmed accessibility
     * gesture never falls through to root, so a replayed tap can never be sent twice.
     */
    fun replayStripTapWithRoute(x: Float, y: Float): PrivilegeRoute? {
        if (!validCoordinates(x, y)) return null
        val xi = x.toInt()
        val yi = y.toInt()
        return issuingTap {
            if (accessibility.connected()) {
                when (accessibility.tapDispatch(xi, yi)) {
                    AccessibilityTapResult.COMPLETED -> return@issuingTap PrivilegeRoute.ACCESSIBILITY
                    AccessibilityTapResult.SUBMITTED_UNCONFIRMED -> return@issuingTap null
                    AccessibilityTapResult.NOT_DISPATCHED -> Unit
                }
            }
            if (suAllowed() && root.runSingleAttempt("input tap $xi $yi")) PrivilegeRoute.SU else null
        }
    }

    private inline fun <T> issuingTap(tap: () -> T): T {
        tapsInFlight.incrementAndGet()
        return try { tap() } finally { tapsInFlight.decrementAndGet() }
    }

    private fun validCoordinates(x: Float, y: Float): Boolean =
        x.isFinite() && y.isFinite() && x >= 0f && y >= 0f && x <= Int.MAX_VALUE && y <= Int.MAX_VALUE

    private fun navigate(rootCommand: String, accessibilityAction: () -> Boolean): Boolean =
        routeInput(
            su = { root.run(rootCommand) },
            accessibility = accessibilityAction,
        ) != null

    private fun routeInput(
        su: () -> Boolean,
        accessibility: () -> Boolean,
    ): PrivilegeRoute? {
        val suAttempt = EffectAttempt(PrivilegeRoute.SU, su)
        val accessibilityAttempt = EffectAttempt(PrivilegeRoute.ACCESSIBILITY, accessibility)
        return if (canSu) ShortOperationRouter.effect(suAttempt, accessibilityAttempt)
        else if (allowSuFallback) ShortOperationRouter.effect(accessibilityAttempt, suAttempt)
        else ShortOperationRouter.effect(accessibilityAttempt)
    }

    companion object {
        private const val TAG = "ha-paneld/screenshot"
        private const val MAX_SCREENSHOT_BYTES = 32L * 1024 * 1024
        private const val ACCESSIBILITY_CAPTURE_TIMEOUT_MS = 3_000L
        private val tapsInFlight = AtomicInteger()

        /** A tap this app issued, for Home Assistant or a navigation bar, is on its way: a touch now may be no person's. */
        val tapping: Boolean get() = tapsInFlight.get() > 0
    }
}
