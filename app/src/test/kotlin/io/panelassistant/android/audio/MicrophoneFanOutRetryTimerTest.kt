package io.panelassistant.android.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        /** Devices made; the fan-out makes one in the same critical section that starts its capture. */
        val devices = AtomicInteger()
        val muted = AtomicBoolean(false)
        val timers = CopyOnWriteArrayList<Timer>()
        /** Every capture thread the fan-out started, so a test can wait for a refused one to finish leaving. */
        val captures = CopyOnWriteArrayList<Thread>()
        var wake: MicLease? = null
        val fan = MicrophoneFanOut(
            deviceFactory = { devices.incrementAndGet(); Device() },
            backoffClockMs = clock::get,
            threadNamePrefix = CAPTURE,
            // Capture threads carry the bare prefix; each lease's delivery worker adds its own suffix and lives on.
            threadFactory = { body, name -> Thread(body, name).also { if (name == CAPTURE) captures += it } },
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
            return opens.get() == count
        }

        /**
         * Joins every capture thread started so far. Each was refused its open, so each ends; until it has, its
         * cleanup can still be under way when a timer's callback runs, and the callback would only defer.
         */
        fun joinCaptures(): Boolean = captures.all { thread -> thread.join(5_000L); !thread.isAlive }

        fun awaitTimers(count: Int): Boolean {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && timers.size < count) Thread.sleep(1L)
            return timers.size == count
        }

        override fun close() {
            assertTrue("the source's teardown completes", fan.shutdown(2_000L))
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
            }, expectedReplacementDelayMs = null),
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            Rig().use { rig ->
                rig.wake = rig.lease()
                if (!rig.awaitOpens(1) || !rig.awaitTimers(1) || !rig.joinCaptures()) {
                    failures += "${row.name}: the refused first open scheduled no retry (${rig.opens.get()} opens, ${rig.timers.size} timers)"
                    return@use
                }
                assertEquals(250L, rig.timers[0].delayMs)
                if (!row.replace(rig) || !rig.joinCaptures()) {
                    failures += "${row.name}: setup did not reach a replacement (${rig.opens.get()} opens, ${rig.timers.size} timers)"
                    return@use
                }
                if (!rig.timers[0].cancelled.get()) {
                    failures += "${row.name}: the replaced timer's handle was not cancelled"
                    return@use
                }
                val opensBefore = rig.opens.get()
                val devicesBefore = rig.devices.get()
                // The replaced timer's callback runs anyway, as one already past its sleep would. A rebuild makes
                // its device before the callback returns, so the count settles the question without waiting.
                rig.timers[0].task()
                if (rig.devices.get() != devicesBefore) {
                    failures += "${row.name}: the replaced timer started a capture (${rig.devices.get()} devices, expected $devicesBefore)"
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
                if (rig.devices.get() != devicesBefore + 1) {
                    failures += "${row.name}: the newest timer started no capture (${rig.devices.get()} devices)"
                    return@use
                }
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
            assertEquals(true, rig.awaitOpens(1) && rig.awaitTimers(1) && rig.joinCaptures())
            rig.timers[0].task()
            assertEquals("the backoff's timer reopens the microphone for the held lease", true, rig.awaitOpens(2))
            assertEquals("and the open that succeeds schedules nothing more", 1, rig.timers.size)
        }
    }

    private companion object {
        const val CAPTURE = "retry-timer-mic"
    }
}
