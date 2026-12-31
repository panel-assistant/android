package io.panelassistant.android.camera

import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log

/** Where a dashboard page's request for the camera is decided: the panel's one camera owner. */
fun interface PageCameraSource {
    /**
     * Keep the camera for a dashboard page, or null when it may not have it: the Camera setting is off, Android's
     * permission is missing, or the camera is open or still closing. Main thread; never blocks.
     * [refused] is told on the main thread, at most once and never after [PageCameraHold.release], that the page
     * may not start using the camera, or may no longer.
     */
    fun reserveForPage(refused: () -> Unit): PageCameraHold?
}

/** The running service's camera owner, for the dashboard. Null refuses every page. */
internal object PageCameraAdmission {
    @Volatile var source: PageCameraSource? = null
}

/**
 * A dashboard page's turn with the camera. The WebView opens the device itself, so for this turn the panel's own
 * session opens nothing, and this keeps the camera light on, without which the page is not granted the camera.
 *
 * Android never says that a page has stopped, only that a camera is free again. So the light and the turn last
 * until [release] has been called *and* no camera is in use, whichever way the page goes.
 *
 * The light's work blocks, so it runs on this turn's own thread, which ends with it.
 */
class PageCameraHold internal constructor(
    private val cameras: CameraManager,
    private val indicator: CameraIndicator,
    private val refused: () -> Unit,
    private val freed: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("ha-paneld-page-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val open = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var releasing = false

    /** The room has been told; only then may the page be granted the camera. */
    @Volatile var lit = false
        private set

    /** Android reports a camera in use. The panel opens none during this turn, so it is the page's. */
    val inUse: Boolean get() = open.isNotEmpty()

    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) { if (open.remove(cameraId)) Log.i(TAG, "page camera closed") }
        override fun onCameraUnavailable(cameraId: String) { if (open.add(cameraId)) Log.i(TAG, "page camera opened") }
    }

    fun begin() {
        cameras.registerAvailabilityCallback(availability, handler)
        handler.post {
            lit = indicator.show()
            if (!lit) refuse()
            handler.postDelayed(::watch, WATCH_MS)
        }
    }

    /** The page may not use the camera any longer. The turn still lasts until the camera is free. */
    fun refuse() {
        main.post { if (!releasing) refused() }
    }

    /** The page is done, or going away. Main thread; repeating it is harmless. */
    fun release() {
        releasing = true
    }

    private fun watch() {
        if (releasing && !(lit && inUse)) {
            cameras.unregisterAvailabilityCallback(availability)
            indicator.hide()
            freed()
            thread.quitSafely()
            return
        }
        if (lit && !indicator.refresh()) refuse()
        handler.postDelayed(::watch, WATCH_MS)
    }

    private companion object {
        const val TAG = "ha-paneld/camera"
        const val WATCH_MS = 1_000L
    }
}
