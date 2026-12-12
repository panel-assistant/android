package io.panelassistant.android.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A recorder the platform refuses when a lease first opens it is retried on the fan-out's backoff timer, and
 * only the newest timer may start that retry. A timer that a hold, the last release, shutdown or a newer
 * failure has replaced can still have its callback run, here in any order the test chooses: it must open
 * nothing, and must leave the newer timer and its backoff in charge.
 */
class MicrophoneFanOutRetryTimerTest {

    private class Timer(val delayMs: Long, val task: () -> Unit) {
        val cancelled = AtomicBoolean(false)
    }

    private inner class Rig : AutoCloseable {
        val clock = AtomicLong(1_000L)
        val refusals = AtomicInteger(1)
        val opens = AtomicInteger()
        val muted = AtomicBoolean(false)
        val timers = CopyOnWriteArrayList<Timer>()
        var wake: MicLease? = null
        val fan = MicrophoneFanOut(
            deviceFactory = { Device() },
            backoffClockMs = clock::get,
            threadNamePrefix = "retry-timer-mic",
            rebuildScheduler = { delayMs, task ->
                val timer = Timer(delayMs, task).also { timers += it }
                AutoCloseable { timer.cancelled.set(true) }
            },
            held = { muted.get() },
        )

        private inner class Device : PcmCaptureDevice {
            private val stopped = LinkedBlockingQueue<Unit>()
            override fun open(): Boolean {
                opens.incrementAndGet()
                return refusals.getAndUpdate { if (it > 0) it - 1 else 0 } == 0
            }
            override fun read(into: ShortArray, offsetSamples: Int, maxSamples: Int): Int {
                stopped.take()
                return 0
            }
            override fun stop() { stopped.offer(Unit) }
            override fun close() {}
        }

        fun lease(purpose: MicPurpose = MicPurpose.WAKE_WORD): MicLease =
            fan.lease(purpose, consumer = object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} }, queueFrames = 8)

        fun awaitOpens(count: Int): Boolean {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && opens.get() < count) Thread.sleep(1L)
            // Lets a capture thread that is starting finish its open before the count is read again.
            Thread.sleep(20L)
            return opens.get() == count
        }

        fun awaitTimers(count: Int): Boolean {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && timers.size < count) Thread.sleep(1L)
            return timers.size == count
        }

        override fun close() {
            fan.shutdown(2_000L)
        }
    }

    private class Row(val name: String, val replace: (Rig) -> Boolean, val expectedReplacementDelayMs: Long?)

    @Test fun onlyTheNewestRetryTimerReopensARefusedMicrophone() {
        val rows = listOf(
            Row("another lease starts capture after the deadline and its open is refused too", { rig ->
                rig.clock.addAndGet(300L)
                rig.refusals.set(1)
                rig.lease(MicPurpose.STREAM)
                rig.awaitOpens(2) && rig.awaitTimers(2)
            }, expectedReplacementDelayMs = 500L),
            Row("a hold cancels it, and the open on release is refused", { rig ->
                rig.muted.set(true)
                rig.fan.holdChanged()
                rig.refusals.set(1)
                rig.muted.set(false)
                rig.fan.holdChanged()
                rig.awaitOpens(2) && rig.awaitTimers(2)
            }, expectedReplacementDelayMs = 250L),
            Row("the last lease closes, and a new lease's open is refused", { rig ->
                rig.wake?.close()
                rig.refusals.set(1)
                rig.wake = rig.lease()
                rig.awaitOpens(2) && rig.awaitTimers(2)
            }, expectedReplacementDelayMs = 250L),
            Row("the source shuts down", { rig ->
                rig.fan.shutdown(2_000L)
                true
            }, expectedReplacementDelayMs = null),
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            Rig().use { rig ->
                rig.wake = rig.lease()
                if (!rig.awaitOpens(1) || !rig.awaitTimers(1)) {
                    failures += "${row.name}: the refused first open scheduled no retry (${rig.opens.get()} opens, ${rig.timers.size} timers)"
                    return@use
                }
                assertEquals(250L, rig.timers[0].delayMs)
                if (!row.replace(rig)) {
                    failures += "${row.name}: setup did not reach a replacement (${rig.opens.get()} opens, ${rig.timers.size} timers)"
                    return@use
                }
                val opensBefore = rig.opens.get()
                // The replaced timer's callback runs anyway, as one already past its sleep would.
                rig.timers[0].task()
                if (!rig.awaitOpens(opensBefore)) {
                    failures += "${row.name}: the replaced timer opened the microphone (${rig.opens.get()} opens, expected $opensBefore)"
                    return@use
                }
                val replacement = rig.timers.getOrNull(1)
                if (row.expectedReplacementDelayMs == null) {
                    if (replacement != null) failures += "${row.name}: a timer was scheduled after shutdown"
                    return@use
                }
                if (replacement == null || replacement.delayMs != row.expectedReplacementDelayMs) {
                    failures += "${row.name}: replacement delay ${replacement?.delayMs}, expected ${row.expectedReplacementDelayMs}"
                    return@use
                }
                replacement.task()
                if (!rig.awaitOpens(opensBefore + 1)) {
                    failures += "${row.name}: the newest timer did not reopen the microphone (${rig.opens.get()} opens)"
                }
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test fun theRetryTimerReopensARefusedMicrophoneOnItsOwn() {
        Rig().use { rig ->
            rig.wake = rig.lease()
            assertEquals(true, rig.awaitOpens(1) && rig.awaitTimers(1))
            rig.timers[0].task()
            assertEquals("the backoff's timer reopens the microphone for the held lease", true, rig.awaitOpens(2))
            assertEquals("and the open that succeeds schedules nothing more", 1, rig.timers.size)
        }
    }
}
