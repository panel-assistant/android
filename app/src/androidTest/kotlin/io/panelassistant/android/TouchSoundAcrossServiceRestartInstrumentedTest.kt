package io.panelassistant.android

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.panelassistant.android.control.TouchSoundController
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: the panel's own touch click is wired to touches exactly while the current service has touch sound on.
 * After a same-process service restart (an ordinary stop and start, which keeps the process-wide touch observer),
 * the stopped service's click is gone: the successor alone plays it, and the owner turning touch sound off silences
 * it. Excludes a process restart, which drops every subscription with the process, and a command still running
 * after teardown's command deadline (teardown stops the HTTP server and joins commands before it closes touch sound).
 *
 * The real service: touch sound goes through the configuration route and the restart through `stopService` and
 * `PaneldService.start`. Dedicated runner: one fresh process and cleared data per method.
 */
@RunWith(AndroidJUnit4::class)
class TouchSoundAcrossServiceRestartInstrumentedTest {
    @Test fun touchSoundTurnedOffAfterARestartPlaysNoClick() = onRunningPanel { config ->
        setTouchSound(config, true)
        awaitClicks("touch sound on wires one click", 1)
        restart(config)
        setTouchSound(config, false)
        awaitClicks("no click plays after the owner turns touch sound off", 0)
    }

    @Test fun aRestartWithTouchSoundOnLeavesOneClick() = onRunningPanel { config ->
        setTouchSound(config, true)
        awaitClicks("touch sound on wires one click", 1)
        restart(config)
        awaitClicks("the successor wires its own click and the stopped service's is gone", 1)
    }

    @Test fun controlTouchSoundTurnedOffWithoutARestart() = onRunningPanel { config ->
        setTouchSound(config, true)
        awaitClicks("touch sound on wires one click", 1)
        setTouchSound(config, false)
        awaitClicks("no click plays after the owner turns touch sound off", 0)
    }

    private fun onRunningPanel(check: (Config) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" },
        )
        val context = instrumentation.targetContext
        val config = Config(context)
        assertEquals("Runner must clear app data before every method", "", config.haUrl)
        // A panel holds both: the click's overlay needs the one it uses for its navigation bar, and touch sound records
        // and restores Android's own touch-sound flag through the settings permission before it turns anything on.
        // The runner grants them before the test starts: changing an app-op kills the process the test runs in.
        assertTrue("The runner must grant the overlay permission", android.provider.Settings.canDrawOverlays(context))
        assertTrue("The runner must grant the settings permission", android.provider.Settings.System.canWrite(context))
        try {
            PaneldService.start(context)
            assertTrue("The panel's local HTTP server must listen", listens(config.httpPort, true))
            check(config)
        } finally {
            context.stopService(Intent(context, PaneldService::class.java))
        }
    }

    /** An ordinary stop and start in the same process: the successor starts once the stopped service has closed. */
    private fun restart(config: Config) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.stopService(Intent(context, PaneldService::class.java))
        assertTrue("the stopped service closes its HTTP server", listens(config.httpPort, false))
        PaneldService.start(context)
        assertTrue("the successor's HTTP server must listen", listens(config.httpPort, true))
    }

    private fun setTouchSound(config: Config, on: Boolean) {
        val (code, text) = post(config, "/api/v1/config", "touch_sound=$on")
        assertTrue("the configuration route must accept touch sound: $text", code < 400)
        assertEquals(on, config.touchSound)
    }

    /** Waits for the process's live click subscriptions to settle at [expected]. */
    private fun awaitClicks(message: String, expected: Int) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline && TouchSoundController.openClickSubscriptions.get() != expected) SystemClock.sleep(100)
        // Settled, not passing through: a late subscription from either service would show here.
        SystemClock.sleep(1_000)
        assertEquals(message, expected, TouchSoundController.openClickSubscriptions.get())
    }

    private fun post(config: Config, path: String, body: String): Pair<Int, String> {
        val c = URL("http://127.0.0.1:${config.httpPort}$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            return code to ((if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty())
        } finally {
            c.disconnect()
        }
    }

    /** Whether the local server reaches the [listening] state within 20 s. */
    private fun listens(port: Int, listening: Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            val open = try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
                true
            } catch (_: IOException) {
                false
            }
            if (open == listening) return true
            SystemClock.sleep(200)
        }
        return false
    }
}
