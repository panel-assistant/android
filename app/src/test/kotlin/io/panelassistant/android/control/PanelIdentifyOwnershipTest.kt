package io.panelassistant.android.control

import io.panelassistant.android.hardware.LedBackend
import io.panelassistant.android.hardware.LedController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identify window and LED each have one owner: an overlay attach the caller gave up on never stays on
 * screen, and the LED hold is released, then restored, by the worker that took it, even when its hardware
 * call outlives the episode.
 */
internal class PanelIdentifyOwnershipTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() = scope.cancel()

    private fun awaitUntil(timeoutMs: Long = 3_000, cond: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms")
    }

    @Test fun anAttachThatRunsAfterTheTimeoutAttachesNothing() {
        var queued: Runnable? = null
        val attaches = AtomicInteger()
        val detaches = AtomicInteger()
        val shown = attachOnMain({ queued = it; true }, 20, attach = { attaches.incrementAndGet(); true }, detach = { detaches.incrementAndGet() })
        assertFalse(shown)
        queued!!.run()
        assertEquals("a late main-thread attach must not put the window up", 0, attaches.get() - detaches.get())
    }

    @Test fun anAttachThatFinishesAfterTheTimeoutTakesItsWindowDown() {
        val release = CountDownLatch(1)
        val attached = AtomicInteger()
        var mainThread: Thread? = null
        val shown = attachOnMain(
            { r -> mainThread = Thread(r).apply { start() }; true },
            20,
            attach = { release.await(2, TimeUnit.SECONDS); attached.incrementAndGet(); true },
            detach = { attached.decrementAndGet() },
        )
        assertFalse(shown)
        release.countDown()
        mainThread!!.join(2_000)
        assertEquals("no window left without an episode to dismiss it", 0, attached.get())
    }

    @Test fun anAttachInTimeShows() {
        val shown = attachOnMain({ it.run(); true }, 1_000, attach = { true }, detach = { error("detached") })
        assertTrue(shown)
    }

    /**
     * A LED whose first write takes [slowMs] whatever interrupts it, like a slow sysfs or HAL call, then keeps
     * the interrupt for the caller. It outlasts the two-second join the episode end once used.
     */
    private class SlowLed(private val slowMs: Long = 2_500) : LedController {
        val entered = CountDownLatch(1)
        private val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val writes = AtomicInteger()
        override fun available() = true
        override fun backend() = LedBackend.LEDJNI
        override fun colorCapable() = true
        @Volatile var last = ""
        override fun setRgb(r: Int, g: Int, b: Int): Boolean { block(); writes.incrementAndGet(); last = "rgb $r,$g,$b"; return true }
        override fun off(): Boolean { block(); writes.incrementAndGet(); last = "off"; return true }
        private fun block() {
            if (!first.getAndSet(false)) return
            entered.countDown()
            val until = System.nanoTime() + slowMs * 1_000_000
            var interrupted = false
            while (System.nanoTime() < until) {
                try { Thread.sleep(10) } catch (_: InterruptedException) { interrupted = true }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    @Test fun aSlowLedWriteStillHandsTheHoldToTheNextEpisodeAndRestoresOnceAfterRelease() {
        val led = SlowLed()
        val effect = LedEffectController(led, scope)
        val restores = mutableListOf<Boolean>()
        val blink = IdentifyLedBlink(effect, restoreLed = { synchronized(restores) { restores += effect.held() } }, stepMs = 10)
        blink.startBlinking()
        assertTrue(led.entered.await(2, TimeUnit.SECONDS))
        blink.stopAndRestore()
        blink.startBlinking()
        awaitUntil(6_000) { led.writes.get() >= 5 }
        assertTrue("the second episode blinks", effect.held())
        assertEquals("no restore lands on the second episode's blink", emptyList<Boolean>(), synchronized(restores) { restores.toList() })
        blink.stopAndRestore()
        awaitUntil { synchronized(restores) { restores.isNotEmpty() } }
        Thread.sleep(50)
        assertEquals("one restore, after the hold was released", listOf(false), synchronized(restores) { restores.toList() })
        assertFalse(effect.held())
    }

    @Test fun teardownDrainsTheLedWorkerSoItRestoresBeforeTheControllerCloses() {
        val led = SlowLed(slowMs = 300)
        val effect = LedEffectController(led, scope)
        val restores = mutableListOf<Boolean>()
        val blink = IdentifyLedBlink(effect, restoreLed = { synchronized(restores) { restores += effect.held() } }, stepMs = 10)
        blink.startBlinking()
        assertTrue(led.entered.await(2, TimeUnit.SECONDS))
        assertTrue("the worker let go within the bound", blink.drain(2_000))
        assertEquals("restored, after the hold was released, before drain returned", listOf(false), synchronized(restores) { restores.toList() })
        assertFalse(effect.held())
    }

    @Test fun aWhiteFrameThatOutlivesTheDrainIsReplacedByThePersistedStateWhenTheLedCloses() {
        val led = SlowLed(slowMs = 1_500)
        val effect = LedEffectController(led, scope)
        val blink = IdentifyLedBlink(effect, restoreLed = { }, stepMs = 10, storedFrame = { io.panelassistant.android.hardware.LedEffects.Frame.Off })
        blink.startBlinking()
        assertTrue(led.entered.await(2, TimeUnit.SECONDS))
        assertFalse("the write is still in the hardware", blink.drain(50))
        effect.close()
        assertEquals("the persisted state is the last write before the LED closes", "off", led.last)
    }

    @Test fun aControllerClosedBetweenReleaseAndReapplyStillShowsThePersistedState() {
        val led = SlowLed(slowMs = 0)
        val effect = LedEffectController(led, scope)
        // The worry: the worker lets go of its hold, then the controller closes before its re-derivation runs.
        val blink = IdentifyLedBlink(effect, restoreLed = { effect.close() }, stepMs = 10, storedFrame = { io.panelassistant.android.hardware.LedEffects.Frame.Off })
        blink.startBlinking()
        awaitUntil { led.writes.get() >= 1 }
        assertTrue(blink.drain(2_000))
        assertEquals("the persisted state was written as the hold was released", "off", led.last)
    }
}
