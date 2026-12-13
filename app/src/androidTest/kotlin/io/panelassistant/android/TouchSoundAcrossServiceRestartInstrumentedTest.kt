package io.panelassistant.android

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.panelassistant.android.control.TouchSoundController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: the panel's own touch click is wired to touches exactly while the current service's controller has
 * touch sound on. When a service stops in a process that lives on, its controller's click is gone: the successor's
 * controller alone plays it, and the owner turning touch sound off silences the panel. Excludes a process restart,
 * which drops every subscription with the process, and a command still running after teardown's command deadline
 * (teardown stops the HTTP server and joins commands before it closes touch sound).
 *
 * Each service generation owns one [TouchSoundController] over the process-wide touch observer, as
 * `ServiceSystemControls` builds it, and teardown calls [TouchSoundController.close] through
 * `ServiceSystemControls.closeTouchSound`. The rows drive that hand-over on the real controller, observer and
 * platform permissions. A real service stop cannot stand in for it here: without the privileged helper the HTTP
 * teardown cannot prove the CDP relay absent, so the service ends the process instead of releasing a successor.
 * Dedicated runner: one fresh process and cleared data per method; the runner grants the overlay and settings
 * permissions a panel holds before the test starts, and the row checks both.
 */
@RunWith(AndroidJUnit4::class)
class TouchSoundAcrossServiceRestartInstrumentedTest {
    private val controllers = mutableListOf<TouchSoundController>()

    @After fun closeControllers() = controllers.forEach { it.close() }

    @Test fun touchSoundTurnedOffAfterASuccessorTakesOverPlaysNoClick() = onPanel {
        val stopped = controller()
        assertTrue(stopped.set(true))
        awaitWired("touch sound on wires one click", stopped to true)
        stopped.close()
        val successor = controller()
        assertTrue(successor.set(true))
        assertTrue(successor.set(false))
        awaitWired("no click plays after the owner turns touch sound off", stopped to false, successor to false)
    }

    @Test fun aSuccessorWithTouchSoundOnLeavesOneClick() = onPanel {
        val stopped = controller()
        assertTrue(stopped.set(true))
        awaitWired("touch sound on wires one click", stopped to true)
        stopped.close()
        val successor = controller()
        assertTrue(successor.set(true))
        awaitWired("the successor wires its own click and the stopped service's is gone", stopped to false, successor to true)
    }

    @Test fun controlTouchSoundTurnedOffWithoutAHandOver() = onPanel {
        val only = controller()
        assertTrue(only.set(true))
        awaitWired("touch sound on wires one click", only to true)
        assertTrue(only.set(false))
        awaitWired("no click plays after the owner turns touch sound off", only to false)
    }

    private fun controller() = TouchSoundController(InstrumentationRegistry.getInstrumentation().targetContext, 1f)
        .also(controllers::add)

    private fun onPanel(check: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" },
        )
        val context = instrumentation.targetContext
        assertTrue("The runner must grant the overlay permission", android.provider.Settings.canDrawOverlays(context))
        assertTrue("The runner must grant the settings permission", android.provider.Settings.System.canWrite(context))
        check()
    }

    /**
     * Waits for each controller's click to settle at its expected state. Each controller is read on its own, not
     * as a process-wide count, because the app's real service starts with the test process and its controller
     * may wire a click of its own from the platform flag the rows change.
     */
    private fun awaitWired(message: String, vararg expected: Pair<TouchSoundController, Boolean>) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun wired(): List<Boolean> {
            var read = emptyList<Boolean>()
            instrumentation.runOnMainSync { read = expected.map { it.first.clickWired() } }
            return read
        }
        val want = expected.map { it.second }
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline && wired() != want) SystemClock.sleep(100)
        // Settled, not passing through: a late subscription from either controller would show here.
        SystemClock.sleep(1_000)
        assertEquals(message, want, wired())
    }
}
