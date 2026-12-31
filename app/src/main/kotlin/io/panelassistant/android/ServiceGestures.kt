package io.panelassistant.android

import android.util.Log
import io.panelassistant.android.assist.VoiceAssistantCoordinator
import io.panelassistant.android.assist.VoiceTestTrigger
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.control.WakeOutcome
import io.panelassistant.android.gesture.PanelGestureDispatcher
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.media.PanelMediaPlayer
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.SingleFlightExecutor

/**
 * The service's gesture primitives, the same ones its other doors use: the screen, the navbar's brightness
 * step and reveal, the launcher (refused under kiosk lock, as the launcher command is), the kiosk lock through
 * the panel's own setting route, Assist, and the `gesture` event. Blocking work runs on one worker; a gesture
 * that arrives while another is still running is dropped rather than queued.
 */
internal class ServiceGestures(
    private val teardownBoundary: ServiceTeardownBoundary,
    private val config: () -> Config,
    private val core: () -> PanelStateCore,
    private val screen: () -> ScreenController,
    private val controls: () -> ServiceSystemControls,
    private val commands: () -> PanelCommandDispatcher,
    private val voice: () -> VoiceAssistantCoordinator,
    private val media: () -> PanelMediaPlayer,
    private val waveDetected: () -> Boolean,
) : PanelGestureDispatcher.Service {
    private val worker = SingleFlightExecutor("ha-paneld-gesture")

    fun start() = PanelGestureRuntime.setService(this)

    fun close(closeOwnerResult: (String, () -> Boolean) -> Unit, deadline: MonotonicDeadline) {
        PanelGestureRuntime.clearService(this)
        closeOwnerResult("gesture worker") {
            worker.closeAndJoin(minOf(deadline.remainingMs(), PaneldService.WAKE_WORKER_JOIN_MS))
        }
    }

    private fun run(action: String, block: () -> Unit) {
        val submitted = worker.execute {
            if (!teardownBoundary.isStopping) {
                runCatching(block).onFailure { Log.w(TAG, "gesture action $action failed", it) }
            }
        }
        if (!submitted) Log.i(TAG, "gesture action $action dropped: the previous one is still running")
    }

    override fun wake() = run("wake") { wakeScreen() }

    private fun wakeScreen() {
        if (screen().ensureOn() == WakeOutcome.WOKEN) core().publishScreenOn()
    }

    override fun screenOff() = run("screen_off") {
        screen().sleep()
        core().publishScreenOff()
    }

    override fun brightness(up: Boolean) = run(if (up) "brightness_up" else "brightness_down") {
        controls().navbar.stepBrightness(up)
    }

    // The worker accepts a single action at a time. Keep the wake and what it reveals in that action.
    override fun navbar(wakeFirst: Boolean) = run("navbar") {
        if (wakeFirst) wakeScreen()
        BuiltinDashboard.requestNavbarReveal()
    }

    override fun launcher(wakeFirst: Boolean) = run("launcher") {
        // Kiosk lock keeps the panel on its dashboard, as the launcher command does.
        if (config().kioskLock) {
            Log.i(TAG, "gesture launcher refused: the dashboard is locked")
            return@run
        }
        if (wakeFirst) wakeScreen()
        if (!controls().system.launchLauncher(config().launcherPackage)) {
            Log.w(TAG, "gesture launcher did not open")
        }
    }

    override fun lock() = run("lock") {
        val wanted = !config().kioskLock
        val outcome = requestKioskSetting(config(), commands, wanted.toString()) { controls().kiosk.apply(false) }
        Log.i(TAG, "gesture dashboard lock ${if (wanted) "on" else "off"}: $outcome")
    }

    override fun assist() = run("assist") {
        val result = voice().trigger()
        if (result != VoiceTestTrigger.Result.Accepted) Log.i(TAG, "gesture Assist not started: $result")
    }

    override fun assistStop() = run("assist_stop") { voice().stopAssist() }

    override fun playPause() = run("play_pause") { media().playPause() }

    override fun detectsWave() = waveDetected()

    override fun report(trigger: String, action: String) = core().publishGesture(trigger, action)

    private companion object {
        const val TAG = "ha-paneld/gesture"
    }
}
