package io.panelassistant.android.platform

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.PixelCopy
import io.panelassistant.android.control.BuiltinDashboard
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional in-app window snapshot boundary (`PixelCopy`, API 26+) for rootless panels that cannot
 * take a full-display screenshot through root, the helper daemon, or Android 11's accessibility
 * capture (`takeScreenshot`). Captures only this app's own display-aligned foreground dashboard
 * window.
 */
interface DashboardSnapshotCapture {
    /** Stable capability advertisement for `screen_access.view` and the dashboard Screenshot card:
     *  true on API 26+ when this panel is configured to use the built-in dashboard, even before
     *  `DashboardActivity` resumes, so Panel Assistant does not cache `view=false` for the session.
     *  A hello supplies its demand selection; callers without a session use the live configuration. */
    fun canOffer(builtinDashboardConfigured: Boolean? = null): Boolean = canCapture()

    /** Whether the built-in dashboard window can be captured right now (API 26+, foreground, registered). */
    fun canCapture(): Boolean = false

    /** Capture the live display-aligned dashboard window as PNG within [timeoutMs], or null. Off-main only. */
    fun capturePng(timeoutMs: Long): ByteArray? = null
}

/** Stable in-app PixelCopy support: API 26+ when this panel uses the built-in dashboard renderer. */
internal fun pixelCopyWindowOffered(sdkInt: Int, builtinDashboardConfigured: Boolean): Boolean =
    sdkInt >= 26 && builtinDashboardConfigured

/** Live capture readiness: API 26+ with a foreground registered [io.panelassistant.android.DashboardActivity]. */
internal fun pixelCopyWindowSupported(sdkInt: Int, foreground: Boolean, registered: Boolean): Boolean =
    sdkInt >= 26 && foreground && registered

/**
 * True only when the window covers the full display 1:1 from `(0, 0)` with unscaled pixels, so
 * image coordinates forwarded by the dashboard preview or Panel Assistant Overview match the exact
 * display coordinates that [io.panelassistant.android.input.PanelAccessibilityService.tap] injects.
 * Offset, cropped, multi-window, or scaled windows are refused rather than misdirecting taps.
 */
internal fun windowMatchesDisplayCoordinates(
    originX: Int,
    originY: Int,
    windowWidth: Int,
    windowHeight: Int,
    displayWidth: Int,
    displayHeight: Int,
    multiWindow: Boolean = false,
    scaleX: Float = 1f,
    scaleY: Float = 1f,
): Boolean =
    !multiWindow &&
        originX == 0 && originY == 0 &&
        windowWidth > 0 && windowHeight > 0 &&
        windowWidth == displayWidth && windowHeight == displayHeight &&
        scaleX == 1f && scaleY == 1f

/**
 * Production [DashboardSnapshotCapture] backed by the currently-foreground
 * [io.panelassistant.android.DashboardActivity]. Advertises stable support via
 * [builtinDashboardConfigured] while gating actual captures on live foreground state.
 */
internal class BuiltinDashboardSnapshot(
    private val builtinDashboardConfigured: () -> Boolean = { false },
    private val sdkInt: () -> Int = { Build.VERSION.SDK_INT },
) : DashboardSnapshotCapture {
    override fun canOffer(builtinDashboardConfigured: Boolean?): Boolean =
        pixelCopyWindowOffered(sdkInt(), builtinDashboardConfigured ?: this.builtinDashboardConfigured())

    override fun canCapture(): Boolean = pixelCopyWindowSupported(
        sdkInt = sdkInt(),
        foreground = BuiltinDashboard.foreground,
        registered = BuiltinDashboard.hasSnapshotCapture(),
    )

    override fun capturePng(timeoutMs: Long): ByteArray? =
        if (!canCapture()) null else BuiltinDashboard.captureSnapshot(timeoutMs)
}

/**
 * Coordinate an asynchronous main-thread window copy off the calling thread with exact-once bitmap
 * ownership across completion, failure, timeout, cancellation and request exceptions.
 *
 * A timed-out caller never recycles a bitmap still owned by RenderThread: setting [abandoned] before
 * claiming any already-delivered bitmap guarantees that either the caller or the late completion
 * callback recycles it exactly once, and always after the copy itself has finished.
 */
internal fun <B : Any> runWindowSnapshotCopy(
    timeoutMs: Long,
    maxBytes: Long,
    isMainThread: () -> Boolean,
    postMain: (Runnable) -> Boolean,
    startOnMain: (onFinished: (bitmap: B, succeeded: Boolean) -> Unit) -> Boolean,
    encodePng: (B) -> ByteArray?,
    recycle: (B) -> Unit,
): ByteArray? {
    if (timeoutMs <= 0L || maxBytes <= 0L || isMainThread()) return null
    val result = AtomicReference<B?>()
    val abandoned = AtomicBoolean(false)
    val done = CountDownLatch(1)
    val posted = postMain(Runnable {
        if (abandoned.get()) {
            done.countDown()
            return@Runnable
        }
        val started = runCatching {
            startOnMain { bitmap, succeeded ->
                if (!succeeded) {
                    runCatching { recycle(bitmap) }
                } else {
                    result.set(bitmap)
                    if (abandoned.get()) {
                        result.getAndSet(null)?.let { runCatching { recycle(it) } }
                    }
                }
                done.countDown()
            }
        }.getOrDefault(false)
        if (!started) done.countDown()
    })
    if (!posted) return null
    val finished = try {
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
    if (!finished) {
        abandoned.set(true)
        result.getAndSet(null)?.let { runCatching { recycle(it) } }
        return null
    }
    val bitmap = result.getAndSet(null) ?: return null
    return try {
        encodePng(bitmap)?.takeIf { it.isNotEmpty() && it.size.toLong() <= maxBytes }
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { recycle(bitmap) }
    }
}

private fun realDisplaySize(activity: Activity): Pair<Int, Int>? = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val bounds = activity.windowManager.maximumWindowMetrics.bounds
        bounds.width() to bounds.height()
    } else {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        activity.windowManager.defaultDisplay.getRealMetrics(dm)
        dm.widthPixels to dm.heightPixels
    }
}.getOrNull()

/**
 * Capture [activity]'s live display-aligned window as PNG via `PixelCopy` (API 26+). Must be called
 * off the main thread; returns null if the activity is not eligible on the UI thread, its window is
 * detached, offset, scaled, multi-window, or does not match display dimensions, the copy fails, or
 * [timeoutMs] expires.
 */
internal fun captureActivityWindowPng(
    activity: Activity,
    timeoutMs: Long,
    maxBytes: Long,
    main: Handler,
    isEligibleOnMain: () -> Boolean,
): ByteArray? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
    return runWindowSnapshotCopy(
        timeoutMs = timeoutMs,
        maxBytes = maxBytes,
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        postMain = { main.post(it) },
        startOnMain = { onFinished ->
            if (!isEligibleOnMain()) {
                false
            } else {
                val window = activity.window
                val decor = window?.decorView
                val displaySize = realDisplaySize(activity)
                val loc = IntArray(2)
                if (window == null || decor == null || !decor.isAttachedToWindow || displaySize == null) {
                    false
                } else {
                    decor.getLocationOnScreen(loc)
                    if (!windowMatchesDisplayCoordinates(
                            originX = loc[0],
                            originY = loc[1],
                            windowWidth = decor.width,
                            windowHeight = decor.height,
                            displayWidth = displaySize.first,
                            displayHeight = displaySize.second,
                            multiWindow = activity.isInMultiWindowMode,
                            scaleX = decor.scaleX,
                            scaleY = decor.scaleY,
                        )
                    ) {
                        Log.w(
                            TAG,
                            "skipping non-display-aligned PixelCopy window " +
                                "origin=(${loc[0]},${loc[1]}) size=${decor.width}x${decor.height} " +
                                "display=${displaySize.first}x${displaySize.second} multiWindow=${activity.isInMultiWindowMode}",
                        )
                        false
                    } else {
                        val bitmap = try {
                            Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                        } catch (error: Throwable) {
                            Log.w(TAG, "could not allocate dashboard snapshot bitmap", error)
                            null
                        }
                        if (bitmap == null) {
                            false
                        } else {
                            try {
                                PixelCopy.request(window, bitmap, { copyResult ->
                                    if (copyResult != PixelCopy.SUCCESS) {
                                        Log.w(TAG, "dashboard PixelCopy failed: $copyResult")
                                    }
                                    onFinished(bitmap, copyResult == PixelCopy.SUCCESS)
                                }, main)
                                true
                            } catch (error: Throwable) {
                                Log.w(TAG, "dashboard PixelCopy request threw", error)
                                runCatching { bitmap.recycle() }
                                false
                            }
                        }
                    }
                }
            }
        },
        encodePng = { bitmap ->
            ByteArrayOutputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) null else out.toByteArray()
            }
        },
        recycle = { it.recycle() },
    )
}

private const val TAG = "ha-paneld/snapshot"
