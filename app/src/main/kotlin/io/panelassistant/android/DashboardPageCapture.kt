package io.panelassistant.android

import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.webkit.PermissionRequest
import io.panelassistant.android.audio.MicrophoneAdmission
import io.panelassistant.android.audio.PageCaptureSession
import io.panelassistant.android.audio.PageCaptureSession.Decision
import io.panelassistant.android.audio.PageCaptureYield
import io.panelassistant.android.camera.PageCameraAdmission
import io.panelassistant.android.camera.PageCameraHold

/**
 * The dashboard's side of a page capturing sound or video: holds the page's permission requests while the wake
 * word lets go of the microphone and the camera light comes on, and grants a request once everything it asked
 * for is ready, or refuses all of it. Main thread only.
 *
 * The camera comes first, so a request refused the camera never pauses the wake word; the page's own script
 * then asks again for the microphone alone.
 */
internal class DashboardPageCapture(
    main: Handler,
    audio: AudioManager,
    /** Asked again before a request is granted: the owner may have muted a page the mute cannot reach since. */
    microphoneAdmitted: () -> Boolean,
    /** The page is using the camera, or its turn has ended. */
    private val cameraWatched: (Boolean) -> Unit,
    /** End the page's capture: a grant cannot be withdrawn, so this reloads the page. */
    private val endPage: (reason: String) -> Unit,
) {
    // Before Android 10 this lists every recording on the device, afterwards this app's own and
    // anonymised others'. Either way, while the wake word is paused, a non-empty list is the page.
    private val recordingNow = { runCatching { audio.activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false) }

    val microphone = PageDevice("microphone", main, PageCaptureSession(
        listening = { MicrophoneAdmission.pageYield },
        yieldable = { MicrophoneAdmission.yieldable() },
        // The shared source reports itself closed as soon as its last lease is released, while its
        // recorder is still stopping on the capture thread; the platform's own list says when it has.
        idle = { MicrophoneAdmission.isIdle() && !recordingNow() },
        recording = recordingNow,
        nowMs = SystemClock::elapsedRealtime,
    ), microphoneAdmitted)

    private var hold: PageCameraHold? = null
    /** A page has been granted the camera in this turn, so it may be using it. */
    private var cameraGiven = false
    private val cameraTurn = object : PageCaptureYield {
        override fun yieldToPage(): Boolean {
            cameraGiven = false
            hold = PageCameraAdmission.source?.reserveForPage(::cameraRefused)
            return hold != null
        }
        override fun resumeAfterPage() {
            cameraWatched(false)
            hold?.release()
            hold = null
        }
    }
    private val camera = PageDevice("camera", main, PageCaptureSession(
        listening = { cameraTurn },
        yieldable = { true },
        idle = { hold?.lit == true },
        recording = {
            val inUse = hold?.inUse == true
            if (cameraGiven && inUse) cameraWatched(true)
            inUse
        },
        nowMs = SystemClock::elapsedRealtime,
        idleWaitMs = LIGHT_WAIT_MS,
    ))

    /** A page of Home Assistant's, admitted by the owner's settings, asks for [resources]. */
    fun request(request: CaptureRequest, resources: Array<String>) {
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE !in resources) {
            microphone.request(request, granted = { request.grant(resources) }, refused = request::deny)
            return
        }
        val refused = {
            request.deny()
            if (!cameraGiven) camera.end()
        }
        val granted = {
            // The turn may have ended while the request waited for the microphone.
            if (hold?.lit == true) {
                cameraGiven = true
                camera.handedOver()
                request.grant(resources)
            } else {
                refused()
            }
        }
        camera.request(request, refused = request::deny, granted = {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in resources) microphone.request(request, granted, refused) else granted()
        })
    }

    /** The page withdrew a request it had not yet been answered on. */
    fun cancel(request: CaptureRequest) {
        val waiting = camera.cancel(request) or microphone.cancel(request)
        if (waiting && !cameraGiven && !camera.waiting) camera.end()
    }

    /** The page or its renderer is going away. */
    fun end() {
        microphone.end()
        camera.end()
    }

    private fun cameraRefused() {
        val given = cameraGiven
        Log.w(TAG, "dashboard page may not use the camera: its light is off, or the owner turned the camera off")
        camera.end()
        if (given) endPage("a page may no longer use the camera")
    }

    private companion object {
        const val TAG = DashboardActivity.TAG
        /** The light answers within about a second; past this its thread is stuck. */
        const val LIGHT_WAIT_MS = 8_000L
    }
}

/** One device a page may capture from: its requests waiting for [session]'s decision, and the timer that asks. */
internal class PageDevice(
    private val name: String,
    private val main: Handler,
    private val session: PageCaptureSession,
    private val admitted: () -> Boolean = { true },
) {
    private class Waiting(val request: CaptureRequest, val granted: () -> Unit, val refused: () -> Unit)

    private val pending = mutableListOf<Waiting>()
    private val poll = Runnable { tick() }

    /** The page holds the device it was granted. */
    val granted: Boolean get() = session.granted

    val waiting: Boolean get() = pending.isNotEmpty()

    fun request(request: CaptureRequest, granted: () -> Unit, refused: () -> Unit) {
        // Asked here too: the request may have waited for another device since the page was admitted.
        if (!admitted()) {
            Log.i(TAG, "dashboard page refused the $name: muted while it waited")
            refused()
            return
        }
        when (session.request()) {
            Decision.GRANT -> {
                Log.i(TAG, "dashboard page granted the $name")
                granted()
            }
            Decision.WAIT -> pending += Waiting(request, granted, refused)
            else -> {
                Log.i(TAG, "dashboard page refused the $name: the panel is using it")
                refused()
            }
        }
        schedule()
    }

    /** A request this granted earlier is only now answered to the page: it had to wait for another device. */
    fun handedOver() = session.handedOver()

    /** Whether [request] was still waiting here. */
    fun cancel(request: CaptureRequest): Boolean {
        val had = pending.removeAll { it.request == request }
        if (had && pending.isEmpty() && !session.granted) end()
        return had
    }

    /** Refuse what is waiting and give the device back. */
    fun end() {
        main.removeCallbacks(poll)
        session.end()
        answer { it.refused() }
    }

    private fun tick() {
        when (session.tick()) {
            Decision.GRANT -> {
                if (!admitted()) {
                    Log.i(TAG, "dashboard page refused the $name: muted while it waited")
                    end()
                    return
                }
                Log.i(TAG, "dashboard page granted the $name")
                answer { it.granted() }
            }
            Decision.REFUSE -> {
                Log.w(TAG, "dashboard page refused the $name: it did not come free in time")
                answer { it.refused() }
            }
            Decision.RELEASED -> Log.i(TAG, "dashboard page stopped using the $name")
            else -> Unit
        }
        schedule()
    }

    private fun answer(with: (Waiting) -> Unit) {
        val answered = pending.toList()
        pending.clear()
        answered.forEach { runCatching { with(it) } }
    }

    private fun schedule() {
        main.removeCallbacks(poll)
        if (session.active) main.postDelayed(poll, PageCaptureSession.POLL_MS)
    }

    private companion object {
        const val TAG = DashboardActivity.TAG
    }
}
