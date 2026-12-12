package io.panelassistant.android.control

import android.content.ContextWrapper
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The vendor hold re-asserts the app's level while the navbar slider can write the same backlight from its
 * own thread. The read of the commanded level and the step run under the controller's write lock, so a
 * slider write that arrives meanwhile lands after the step and is the level the panel keeps.
 */
class BrightnessReassertLockTest {

    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    @Test fun aBrightnessSetWhileTheReassertRunsLandsAfterItAndWins() {
        val setting = object : BrightnessSetting {
            @Volatile var value: Int? = 128
            override fun write(value: Int): Boolean { this.value = value; return true }
            override fun read(): Int? = value
        }
        val brightness = BrightnessController(
            object : ContextWrapper(null) {}, FakeDaemon(), BacklightScale.IDENTITY, setting,
        )
        val started = CountDownLatch(1)
        lateinit var navbar: Thread
        val stepped = brightness.reassertCommandedIf { level ->
            navbar = thread { started.countDown(); brightness.setBrightness(180) }
            started.await()
            navbar.join(300)
            assertTrue("the slider's write waits for the re-assert", navbar.isAlive)
            level == 128
        }
        navbar.join(5_000)
        assertTrue(stepped)
        assertEquals(180, brightness.getCommanded())
    }
}
