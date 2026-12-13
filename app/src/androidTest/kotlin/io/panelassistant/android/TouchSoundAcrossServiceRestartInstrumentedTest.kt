package io.panelassistant.android

import android.media.SoundPool
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.panelassistant.android.control.TouchSoundController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Invariant: the panel's own touch click plays exactly while the current service's controller has touch sound on.
 * When a service stops in a process that lives on, its controller's click is unsubscribed and its pool released
 * before a successor may start: the successor's controller alone plays it, and the owner turning touch sound off
 * silences the panel. Excludes a process restart, which drops every subscription with the process.
 *
 * Each service generation owns one [TouchSoundController] over the process-wide touch observer, as
 * `ServiceSystemControls` builds it. The rows drive it through the entry points the service registers: startup's
 * settle and retry (`reassert`), Home Assistant's touch-sound command (`apply`), and teardown's [close], whose future
 * the service finalizer waits for before it releases a successor (it ends the process instead if that never
 * completes). A real touch on the screen reaches the shared observer, and each row counts what reached each
 * controller's click. A real service stop cannot stand in for the hand-over here: without the privileged helper
 * the HTTP teardown cannot prove the CDP relay absent, so the service ends the process instead of releasing a
 * successor. Dedicated runner: one fresh process and cleared data per method; the runner grants the overlay and
 * settings permissions a panel holds before the test starts, and the row checks both.
 */
@RunWith(AndroidJUnit4::class)
class TouchSoundAcrossServiceRestartInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val controllers = mutableListOf<TouchSoundController>()

    @After fun closeControllers() = controllers.forEach { it.close() }

    @Test fun touchSoundTurnedOffAfterASuccessorTakesOverPlaysNoClick() = onPanel {
        val stopped = startedOn()
        val pool = stopServiceGeneration(stopped)
        val successor = startedOn()
        assertTrue(successor.apply(false).applied)
        assertEquals("no click plays after the owner turns touch sound off", listOf(0, 0), touch(stopped, successor))
        assertReleased(pool)
    }

    @Test fun aSuccessorWithTouchSoundOnLeavesOneClick() = onPanel {
        val stopped = startedOn()
        val pool = stopServiceGeneration(stopped)
        val successor = startedOn()
        val heard = touch(stopped, successor)
        assertEquals("the stopped service's click is gone", 0, heard[0])
        assertTrue("the successor plays its own click", heard[1] > 0)
        assertReleased(pool)
    }

    @Test fun aStoppedServicesControllerAskedAgainStaysSilent() = onPanel {
        val stopped = startedOn()
        val pool = stopServiceGeneration(stopped)
        // A startup retry or a late command reaching the stopped generation's controller.
        assertTrue(stopped.reassert(true, settle = false).applied)
        SystemClock.sleep(1_000)
        assertEquals("the stopped service's click never comes back", listOf(0), touch(stopped))
        assertReleased(pool)
    }

    @Test fun controlTouchSoundTurnedOffWithoutAHandOver() = onPanel {
        val only = startedOn()
        assertTrue("a touch plays the click while touch sound is on", touch(only)[0] > 0)
        assertTrue(only.apply(false).applied)
        SystemClock.sleep(1_000)
        assertEquals("no click plays after the owner turns touch sound off", listOf(0), touch(only))
    }

    /** A controller turned on as service startup does, with its click loaded and wired. */
    private fun startedOn(): TouchSoundController {
        val controller = TouchSoundController(instrumentation.targetContext, 1f).also(controllers::add)
        assertTrue(controller.reassert(true, settle = true).applied)
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline && loaded(controller) == null) SystemClock.sleep(100)
        assertNotNull("the click sample loads", loaded(controller))
        return controller
    }

    /** Service teardown for [controller]'s generation: the pool it played, and its close as the finalizer awaits it. */
    private fun stopServiceGeneration(controller: TouchSoundController): Pair<SoundPool, Int> {
        val pool = requireNotNull(loaded(controller))
        assertNotEquals("the probe plays on a live pool", 0, play(pool))
        controller.close().get(5, TimeUnit.SECONDS)
        return pool
    }

    private fun assertReleased(pool: Pair<SoundPool, Int>) =
        assertEquals("the stopped service's pool is released", 0, play(pool))

    /** Silent play on [pool]: a stream id while it is live, 0 once released. */
    private fun play(pool: Pair<SoundPool, Int>): Int {
        var stream = 0
        instrumentation.runOnMainSync { stream = pool.first.play(pool.second, 0f, 0f, 1, 0, 1f) }
        return stream
    }

    private fun loaded(controller: TouchSoundController): Pair<SoundPool, Int>? {
        var click: Pair<SoundPool, Int>? = null
        instrumentation.runOnMainSync { click = controller.loadedClick() }
        return click
    }

    /** One real touch on the screen, and how many touches reached each controller's click. */
    private fun touch(vararg controllers: TouchSoundController): List<Int> {
        val before = controllers.map { it.touchesHeard.get() }
        device.click(device.displayWidth / 2, device.displayHeight / 2)
        instrumentation.waitForIdleSync()
        // Settled, not passing through: a late dispatch to either controller would show here.
        SystemClock.sleep(1_000)
        return controllers.mapIndexed { index, controller -> controller.touchesHeard.get() - before[index] }
    }

    private fun onPanel(check: () -> Unit) {
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" },
        )
        val context = instrumentation.targetContext
        assertTrue("The runner must grant the overlay permission", android.provider.Settings.canDrawOverlays(context))
        assertTrue("The runner must grant the settings permission", android.provider.Settings.System.canWrite(context))
        // An empty launcher under the touch, so it opens nothing.
        device.pressHome()
        device.waitForIdle()
        check()
    }
}
