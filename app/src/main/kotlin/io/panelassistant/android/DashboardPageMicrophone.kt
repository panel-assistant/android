package io.panelassistant.android

import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.webkit.PermissionRequest
import io.panelassistant.android.audio.MicrophoneAdmission
import io.panelassistant.android.audio.PageMicrophoneSession
import io.panelassistant.android.audio.PageMicrophoneSession.Decision

/**
 * The dashboard's side of a page recording: holds the page's permission requests while the wake word
 * lets go of the microphone, grants them once it is free, and watches the platform's active recordings
 * to say when the page has finished. The decisions are [PageMicrophoneSession]'s; this only carries
 * them to the WebView on the main thread.
 */
internal class DashboardPageMicrophone(
    private val main: Handler,
    audio: AudioManager,
    /** Asked again as a waiting request is granted: the owner may have muted a page the mute cannot reach since. */
    private val admitted: () -> Boolean = { true },
) {
    // Before Android 10 this lists every recording on the device, afterwards this app's own and
    // anonymised others'. Either way, while the wake word is paused, a non-empty list is the page.
    private val recordingNow = { runCatching { audio.activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false) }

    private val session = PageMicrophoneSession(
        listening = { MicrophoneAdmission.pageYield },
        yieldable = { MicrophoneAdmission.yieldable() },
        // The shared source reports itself closed as soon as its last lease is released, while its
        // recorder is still stopping on the capture thread; the platform's own list says when it has.
        idle = { MicrophoneAdmission.isIdle() && !recordingNow() },
        recording = recordingNow,
        nowMs = SystemClock::elapsedRealtime,
    )
    private val pending = mutableListOf<Pair<PermissionRequest, Array<String>>>()
    private val poll = Runnable { tick() }

    /** A page holds the microphone it was granted. */
    val granted: Boolean get() = session.granted

    /** A page of Home Assistant's, admitted by the owner's setting, asks for [resources]. */
    fun request(request: PermissionRequest, resources: Array<String>) {
        when (session.request()) {
            Decision.GRANT -> {
                Log.i(TAG, "dashboard page granted the microphone")
                request.grant(resources)
            }
            Decision.WAIT -> pending += request to resources
            else -> {
                Log.i(TAG, "dashboard page refused the microphone: the panel is using it")
                request.deny()
            }
        }
        schedule()
    }

    /** The page withdrew a request it had not yet been answered on. */
    fun cancel(request: PermissionRequest) {
        val had = pending.removeAll { it.first === request }
        if (had && pending.isEmpty() && !session.granted) end()
    }

    /** The page or its renderer is going away: deny what is waiting and let the wake word listen again. */
    fun end() {
        main.removeCallbacks(poll)
        pending.forEach { runCatching { it.first.deny() } }
        pending.clear()
        session.end()
    }

    private fun tick() {
        when (session.tick()) {
            Decision.GRANT -> {
                if (!admitted()) {
                    Log.i(TAG, "dashboard page refused the microphone: muted while it waited")
                    end()
                    return
                }
                Log.i(TAG, "dashboard page granted the microphone")
                pending.forEach { runCatching { it.first.grant(it.second) } }
                pending.clear()
            }
            Decision.REFUSE -> {
                Log.w(TAG, "dashboard page refused the microphone: it did not come free in time")
                pending.forEach { runCatching { it.first.deny() } }
                pending.clear()
            }
            Decision.RELEASED -> Log.i(TAG, "dashboard page stopped recording")
            else -> Unit
        }
        schedule()
    }

    private fun schedule() {
        main.removeCallbacks(poll)
        if (session.active) main.postDelayed(poll, PageMicrophoneSession.POLL_MS)
    }

    private companion object {
        const val TAG = DashboardActivity.TAG
    }
}
