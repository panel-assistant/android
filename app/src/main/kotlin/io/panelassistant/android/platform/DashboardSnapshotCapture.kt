package io.panelassistant.android.platform

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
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
 * capture (`takeScreenshot`). Captures only this app's own foreground dashboard window.
 */
interface DashboardSnapshotCapture {
    /** Whether the built-in dashboard window can be captured now (API 26+, foreground, registered). */
    fun canCapture(): Boolean = false

    /** Capture the live dashboard window as PNG within [timeoutMs], or null. Never call on the main thread. */
    fun capturePng(timeoutMs: Long): ByteArray? = null
}

/** `PixelCopy.request(Window, Bitmap, ...)` arrived in Android 8.0 (API 26) and needs a live foreground window. */
internal fun pixelCopyWindowSupported(sdkInt: Int, foreground: Boolean, registered: Boolean): Boolean =
    sdkInt >= 26 && foreground && registered

/** Production [DashboardSnapshotCapture] backed by the currently-foreground [io.panelassistant.android.DashboardActivity]. */
internal object BuiltinDashboardSnapshot : DashboardSnapshotCapture {
    override fun canCapture(): Boolean = pixelCopyWindowSupported(
        sdkInt = Build.VERSION.SDK_INT,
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

/**
 * Capture [activity]'s live window as PNG via `PixelCopy` (API 26+). Must be called off the main
 * thread; returns null if the activity is not eligible on the UI thread, its window is detached or
 * empty, the copy fails, or [timeoutMs] expires.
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
                if (window == null || decor == null || !decor.isAttachedToWindow || decor.width <= 0 || decor.height <= 0) {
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
