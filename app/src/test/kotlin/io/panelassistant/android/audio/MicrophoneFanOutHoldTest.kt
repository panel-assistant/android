package io.panelassistant.android.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's microphone mute holds the shared source. While it is on, no capture starts for any reason, a
 * running one is stopped, nothing still queued is delivered and the source never reports an error. Once it is
 * released, capture comes straight back for the leases still held.
 *
 * Driven through the real capture device over scripted recorders, with the rebuild timer replaced by one the
 * test fires and the backoff clock frozen, so a retry the backoff would refuse shows as a recorder that never
 * starts. Gates on the device and the capture thread hold each race window open on purpose.
 */
class MicrophoneFanOutHoldTest {

    private val muted = AtomicBoolean(false)

    /** Runs once, on the capture thread, inside its next read of the mute and after the value has been taken. */
    private val onCaptureRead = AtomicReference<(() -> Unit)?>(null)

    private val builds = AtomicInteger()
    private val recorders = CopyOnWriteArrayList<FakeRecorder>()
    private val delays = CopyOnWriteArrayList<Long>()
    private val timers = LinkedBlockingQueue<() -> Unit>()
    private val cancelled = AtomicInteger()
    private val gates = CopyOnWriteArrayList<CountDownLatch>()
    private val captureThreads = CopyOnWriteArrayList<Thread>()

    /** When set, the first device's open waits here with its recorder built and not yet started. */
    @Volatile private var openGate: CountDownLatch? = null
    private val openParked = CountDownLatch(1)

    /** When set, a device's close waits here after releasing its recorder, before the capture thread finishes. */
    @Volatile private var closeGate: CountDownLatch? = null

    /** When set, a capture thread waits here before its body runs, so before it asks to be admitted. */
    @Volatile private var startGate: CountDownLatch? = null
    private val startParked = CountDownLatch(1)

    private val fan = MicrophoneFanOut(
        deviceFactory = {
            val first = builds.incrementAndGet() == 1
            val device = AudioRecordCaptureDevice(
                { FakeRecorder(blockWhenIdle = true).also(recorders::add) },
                afterConstruction = {
                    val gate = openGate
                    if (first && gate != null) {
                        openParked.countDown()
                        gate.await(10L, TimeUnit.SECONDS)
                    }
                },
            )
            object : PcmCaptureDevice by device {
                override fun close() {
                    device.close()
                    closeGate?.await(10L, TimeUnit.SECONDS)
                }
            }
        },
        backoffClockMs = { 1_000L },
        threadNamePrefix = CAPTURE_THREAD,
        threadFactory = { body, name ->
            if (name == CAPTURE_THREAD) {
                Thread({
                    startGate?.let {
                        startParked.countDown()
                        it.await(10L, TimeUnit.SECONDS)
                    }
                    body.run()
                }, name).also(captureThreads::add)
            } else {
                Thread(body, name)
            }
        },
        rebuildScheduler = { delayMs, task ->
            delays.add(delayMs)
            timers.put(task)
            AutoCloseable { cancelled.incrementAndGet() }
        },
        held = {
            val seen = muted.get()
            if (Thread.currentThread().name == CAPTURE_THREAD) onCaptureRead.getAndSet(null)?.invoke()
            seen
        },
    )

    @After
    fun shutdown() {
        gates.forEach { it.countDown() }
        fan.shutdown(2_000L)
    }

    @Test
    fun aSourceMutedFromTheStartNeverBuildsACaptureForAnyLease() {
        muted.set(true)
        val leases = MicPurpose.values().map { fan.lease(it, consumer = Script(), queueFrames = 8) }
        leases[0].pause()
        leases[0].resume()
        fan.holdChanged()

        assertEquals("no capture device is built while muted, whatever the purpose", 0, builds.get())
        val state = fan.state.value
        assertTrue("the holders are published as held, was $state", state is MicState.Open && state.held)
        val holders = (state as MicState.Open).holders
        assertEquals("every lease is still held", MicPurpose.values().size, holders.size)
        assertTrue("and none is active", holders.none { it.active })
        assertTrue("no lease reports itself active", leases.none { it.active })

        leases.forEach { it.close() }
        assertEquals("closing the held leases closes the source", MicState.Closed, fan.state.value)
        assertTrue("a muted source shuts down cleanly", fan.shutdown(2_000L))
        muted.set(false)
        fan.holdChanged()
        assertEquals("nothing is ever built, not even by a release after shutdown", 0, builds.get())
    }

    @Test
    fun muteMidCaptureStopsTheMicrophoneAndNothingStillQueuedIsHeard() {
        val gate = gate()
        val busy = Script(gateOn = 1, gate = gate)
        val sibling = Script()
        // Taken first, so on every frame the busy lease is offered it before the sibling is.
        val busyLease = fan.lease(MicPurpose.ASSIST, consumer = busy, queueFrames = 32)
        fan.lease(MicPurpose.WAKE_WORD, consumer = sibling, queueFrames = 32)
        awaitTrue("the microphone starts") { recorders.size == 1 && recorders[0].recording }
        recorders[0].offer(frame(1))
        awaitTrue("the busy consumer is inside its first frame") { busy.events == listOf("frame 1") }
        recorders[0].offer(frame(2))
        recorders[0].offer(frame(3))
        awaitTrue("frames 2 and 3 are queued behind it") { sibling.frameCount() == 3 }

        val closing = gate()
        closeGate = closing
        hold()
        hold() // a repeat changes nothing

        awaitTrue("the mute stops and releases the microphone") { recorders[0].released.get() == 1 }
        // The capture thread is parked in its close, so this is the mute's own publication.
        val state = fan.state.value
        assertTrue("the source is published as held, was $state", state is MicState.Open && state.held)
        val holders = (state as MicState.Open).holders
        assertTrue("both leases are listed and neither is active: $holders", holders.size == 2 && holders.none { it.active })
        assertFalse("the busy lease is not active", busyLease.active)
        assertEquals("nothing reopens the microphone", 1, builds.get())

        gate.countDown()
        awaitTrue("the busy consumer finishes the frame it was handed before the mute") { busy.events.contains("done 1") }
        staysFalse("nothing still queued is delivered after the mute") { busy.events.size > 2 }
        assertEquals("the sibling hears nothing more", 3, sibling.frameCount())

        release()
        assertEquals("a capture still on its way out is not doubled", 1, builds.get())
        closing.countDown()
        awaitTrue("the release hands capture on as the old one finishes") { recorders.size == 2 && recorders[1].recording }
        recorders[1].offer(frame(9))
        awaitTrue("the busy lease hears the new capture") { busy.events.contains("frame 9") }
        assertEquals(
            "after one reset, and with nothing from before the mute",
            listOf("frame 1", "done 1", "reset", "frame 9"),
            busy.events.toList(),
        )
        awaitTrue("the sibling hears it too") { sibling.frameCount() == 4 }
        assertEquals("the sibling is reset once as well", 1, sibling.events.count { it == "reset" })
        val open = fan.state.value
        assertTrue("the source is open and no longer held, was $open", open is MicState.Open && !open.held)
    }

    @Test
    fun whileMutedNeitherTheRebuildTimerNorAResumeNorANewLeaseReopensTheMicrophone() {
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = Script(), queueFrames = 32)
        awaitTrue("the microphone starts") { recorders.size == 1 && recorders[0].recording }
        recorders[0].offerCode(MIC_READ_DEAD_OBJECT)
        awaitTrue("the lost recorder latches an error") { fan.state.value is MicState.Error }
        assertEquals("and a rebuild is scheduled", listOf(250L), delays.toList())

        hold()
        assertEquals("the mute cancels the pending rebuild", 1, cancelled.get())
        val state = fan.state.value
        assertTrue("a muted source reports no error, was $state", state is MicState.Open && state.held)

        fireNextTimer()
        assertEquals("a rebuild timer that fires anyway rebuilds nothing", 0, fan.rebuilds)
        lease.pause()
        lease.resume()
        val second = fan.lease(MicPurpose.CALIBRATION, consumer = Script(), queueFrames = 8)
        assertEquals("nothing reopens the microphone while muted", 1, builds.get())
        val after = fan.state.value
        assertTrue(
            "both leases are held and the source is still muted, not in error: $after",
            after is MicState.Open && after.held && after.holders.size == 2,
        )
        second.close()
        lease.close()
    }

    @Test
    fun releasingTheMuteReopensAtOnceWithoutBackoffAndResetsOnlyLeasesThatHeardAudio() {
        val wake = Script()
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = wake, queueFrames = 32)
        awaitTrue("the microphone starts") { recorders.size == 1 && recorders[0].recording }
        recorders[0].offer(frame(1))
        awaitTrue("the wake lease hears it") { wake.frameCount() == 1 }
        // With the backoff clock frozen, only the mute can clear this failure's retry window.
        recorders[0].offerCode(MIC_READ_DEAD_OBJECT)
        awaitTrue("the lost recorder latches an error") { fan.state.value is MicState.Error }

        hold()
        val late = Script()
        val lateLease = fan.lease(MicPurpose.CALIBRATION, consumer = late, queueFrames = 32)
        release()
        release() // a repeat changes nothing

        awaitTrue("the release reopens the microphone with the backoff clock unmoved") {
            recorders.size == 2 && recorders[1].recording
        }
        recorders[1].offer(frame(2))
        awaitTrue("the wake lease hears the new capture") { wake.frameCount() == 2 }
        awaitTrue("the lease taken while muted hears it too") { late.frameCount() == 1 }
        assertEquals("the wake lease is reset once and told of no loss", listOf("frame 1", "reset", "frame 2"), wake.events.toList())
        assertEquals("the lease taken while muted starts clean", listOf("frame 2"), late.events.toList())
        assertEquals("one capture is started for the release", 2, builds.get())
        val open = fan.state.value
        assertTrue("the source is open and no longer held, was $open", open is MicState.Open && !open.held)

        recorders[1].offerCode(MIC_READ_DEAD_OBJECT)
        awaitTrue("a later failure schedules a rebuild") { delays.size == 2 }
        assertEquals("from the first backoff step: the mute forgot the earlier failure", listOf(250L, 250L), delays.toList())
        lateLease.close()
        lease.close()
    }

    @Test
    fun aMuteTheCaptureThreadSeesBeforeHoldChangedEndsCaptureAtTheNextFrame() {
        val wake = Script()
        fan.lease(MicPurpose.WAKE_WORD, consumer = wake, queueFrames = 32)
        awaitTrue("the microphone starts") { recorders.size == 1 && recorders[0].recording }
        recorders[0].offer(frame(1))
        awaitTrue("audio flows") { wake.frameCount() == 1 }

        muted.set(true) // holdChanged() has not run yet
        recorders[0].offer(frame(2))

        awaitTrue("capture ends at the next frame and releases the microphone") { recorders[0].released.get() == 1 }
        assertEquals("that frame goes nowhere", listOf("frame 1"), wake.events.toList())
        awaitTrue("the source is published as held") { (fan.state.value as? MicState.Open)?.held == true }
    }

    @Test
    fun aCaptureStartedJustBeforeTheMuteNeverOpensTheMicrophone() {
        val parked = gate()
        startGate = parked
        fan.lease(MicPurpose.WAKE_WORD, consumer = Script(), queueFrames = 8)
        assertTrue("the capture thread is started and parked short of its admission", startParked.await(5L, TimeUnit.SECONDS))

        muted.set(true) // holdChanged() has not run yet
        parked.countDown()
        val capture = captureThreads.single()
        capture.join(5_000L)

        assertFalse("the capture thread has finished", capture.isAlive)
        assertEquals("it never built a recorder", 0, recorders.size)
        val state = fan.state.value
        assertTrue("the source is published as held, was $state", state is MicState.Open && state.held)
    }

    @Test
    fun aMuteSeenBeforeHoldChangedIsNeverReportedAsAnError() {
        fan.lease(MicPurpose.WAKE_WORD, consumer = Script(), queueFrames = 8)
        awaitTrue("the microphone starts") { recorders.size == 1 && recorders[0].recording }
        recorders[0].offerCode(MIC_READ_DEAD_OBJECT)
        awaitTrue("the lost recorder latches an error") { fan.state.value is MicState.Error }

        muted.set(true) // holdChanged() has not run yet
        fan.lease(MicPurpose.CALIBRATION, consumer = Script(), queueFrames = 8)
        val state = fan.state.value
        assertTrue("the next publication reports the mute, not the error, was $state", state is MicState.Open && state.held)

        fireNextTimer()
        assertEquals("the pending rebuild does not reopen the microphone", 1, builds.get())
    }

    @Test
    fun aFrameReadAsTheMuteLandsIsNotQueuedBehindIt() {
        val wake = Script()
        fan.lease(MicPurpose.WAKE_WORD, consumer = wake, queueFrames = 32)
        awaitTrue("the microphone starts") { recorders.size == 1 && recorders[0].recording }
        recorders[0].offer(frame(1))
        awaitTrue("audio flows") { wake.frameCount() == 1 }

        // The narrowest interleaving: the capture thread has read frame 2 and found the microphone not muted,
        // and the whole mute, holdChanged() included, completes before it fans that frame out.
        onCaptureRead.set { hold() }
        recorders[0].offer(frame(2))

        awaitTrue("the mute releases the microphone") { recorders[0].released.get() == 1 }
        staysFalse("the frame read before the stop is not delivered after it") { wake.frameCount() > 1 }
    }

    @Test
    fun aMuteThatInterruptsAnOpenLatchesNoErrorAndAQuickReleaseReopensAtOnce() {
        val opening = gate()
        openGate = opening
        fan.lease(MicPurpose.WAKE_WORD, consumer = Script(), queueFrames = 8)
        assertTrue("the open is parked with its recorder built and not started", openParked.await(5L, TimeUnit.SECONDS))

        hold()
        release() // before the interrupted open has even failed
        opening.countDown()

        awaitTrue("the release reopens the microphone with the backoff clock unmoved") {
            recorders.size == 2 && recorders[1].recording
        }
        assertEquals("the interrupted open never started its recorder", 0, recorders[0].started.get())
        val state = fan.state.value
        assertTrue("the source is open, not in error, was $state", state is MicState.Open && !state.held)
    }

    // ---- harness ---------------------------------------------------------------------------------

    /** Writes down what it is handed, in order. Inside the frame whose samples are [gateOn], it waits for [gate]. */
    private class Script(private val gateOn: Int? = null, private val gate: CountDownLatch? = null) : PcmConsumer {
        val events = CopyOnWriteArrayList<String>()

        fun frameCount(): Int = events.count { it.startsWith("frame ") }

        override fun onFrame(frame: PcmFrame) {
            val value = frame.samples[0].toInt()
            events.add("frame $value")
            if (value == gateOn) {
                gate?.await(10L, TimeUnit.SECONDS)
                events.add("done $value")
            }
        }

        override fun onDropped(count: Int) {
            events.add("dropped $count")
        }

        override fun onReset() {
            events.add("reset")
        }
    }

    private fun hold() {
        muted.set(true)
        fan.holdChanged()
    }

    private fun release() {
        muted.set(false)
        fan.holdChanged()
    }

    private fun frame(value: Int) = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { value.toShort() }

    private fun gate(): CountDownLatch = CountDownLatch(1).also { gates.add(it) }

    private fun fireNextTimer() {
        val task = timers.poll(5L, TimeUnit.SECONDS)
        assertNotNull("a rebuild was scheduled", task)
        task!!.invoke()
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !condition()) Thread.sleep(1L)
        assertTrue("$what — not satisfied within ${timeoutMs}ms", condition())
    }

    /** Fails the moment [condition] holds within [forMs]; a delivery that is going to happen lands well inside it. */
    private fun staysFalse(what: String, forMs: Long = 300L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + forMs
        while (System.currentTimeMillis() < deadline) {
            assertFalse(what, condition())
            Thread.sleep(2L)
        }
        assertFalse(what, condition())
    }

    private companion object {
        const val CAPTURE_THREAD = "test-mic"
    }
}
